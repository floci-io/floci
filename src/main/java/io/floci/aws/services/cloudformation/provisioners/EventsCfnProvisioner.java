package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridge.model.ApiDestination;
import io.floci.aws.services.eventbridge.model.BatchParameters;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.services.eventbridge.model.ConnectionState;
import io.floci.aws.services.eventbridge.model.EcsParameters;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.eventbridge.model.HttpParameters;
import io.floci.aws.services.eventbridge.model.InputTransformer;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.RuleState;
import io.floci.aws.services.eventbridge.model.SqsParameters;
import io.floci.aws.services.eventbridge.model.Target;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * CloudFormation provisioning for EventBridge: {@code AWS::Events::Rule},
 * {@code AWS::Events::EventBus} and {@code AWS::Events::EventBusPolicy}. Extracted from
 * the former CloudFormation monolith.
 *
 * <p>Two of these types are served by the {@link #delete(StackResource, String)} override rather
 * than the id-only form: an event bus remembers the creation time that proves the stack still owns
 * it, and a rule saved before its physical id carried its custom bus finds that bus in the
 * {@code EventBusName} attribute it stored.
 */
@ApplicationScoped
public class EventsCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(EventsCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final String DEFAULT_EVENT_BUS = "default";
    private static final String EVENT_BUS_RESOURCE_PREFIX = "event-bus/";
    /** Joins a custom bus to the rule name in a rule's physical id; neither name can contain it. */
    private static final char RULE_ID_SEPARATOR = '|';
    private static final List<String> RULE_IDENTITY_ATTRIBUTES = List.of("EventBusName", "Arn", "RuleName");

    /** The shape AWS::Events::Rule's resource schema declares for its targets. */
    private static final String TARGETS = CfnPropertyTypes.propertyShape("AWS::Events::Rule", "Targets");

    private static final String CONNECTION = "AWS::Events::Connection";
    private static final String EVENT_BUS_CREATED_TIME_ATTR = "FlociEventBusCreatedTime";
    private static final String EVENT_BUS_MANAGED_TAG_KEYS_ATTR = "FlociEventBusManagedTagKeys";
    private static final String EVENT_BUS_MANAGED_POLICY_ATTR = "FlociEventBusManagedPolicy";
    private static final Set<String> EVENT_BUS_SUPPORTED_PROPERTIES =
            Set.of("Name", "EventSourceName", "Description", "Tags", "Policy");
    private static final Pattern EVENT_BUS_TAG_PATTERN =
            Pattern.compile("[\\p{L}\\p{N}\\p{Z}_.:/=+\\-@]*");
    private static final Pattern STATEMENT_ID_PATTERN = Pattern.compile("[a-zA-Z0-9\\-_]+");
    private static final int STATEMENT_ID_MAX_LENGTH = 64;
    /** Connection properties an update cannot clear (EventBridge keeps an omitted field) or replace. */
    private static final Set<String> CONNECTION_REFUSED_DROPS = Set.of(
            "Name", "AuthorizationType", "AuthParameters");
    /**
     * Connection properties a template that drops them clears. A dropped {@code Description} is not
     * among them: CloudFormation leaves it as it is, and only an explicit empty string clears it.
     */
    private static final Set<String> CONNECTION_CLEARED_DROPS = Set.of(
            "InvocationConnectivityParameters", "KmsKeyIdentifier");

    private final EventBridgeService eventBridgeService;

    @Inject
    public EventsCfnProvisioner(EventBridgeService eventBridgeService) {
        this.eventBridgeService = eventBridgeService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::Events::Rule", "AWS::Events::EventBus", "AWS::Events::EventBusPolicy",
                "AWS::Events::ApiDestination", "AWS::Events::Connection");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case "AWS::Events::Rule" -> provisionRule(r, props, ctx);
            case "AWS::Events::EventBus" -> provisionEventBus(r, props, ctx);
            case "AWS::Events::EventBusPolicy" -> provisionEventBusPolicy(r, props, ctx);
            case "AWS::Events::ApiDestination" -> provisionApiDestination(r, props, ctx);
            case "AWS::Events::Connection" -> provisionConnection(r, props, ctx);
            default -> throw new IllegalStateException(
                    "EventsCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    /**
     * An event bus needs its stored creation time, which the physical id cannot carry; deleting
     * it by id alone would skip the ownership check. A rule's physical id names its custom bus, but
     * a rule saved before it did has only the rule name there and its bus in the stored
     * {@code EventBusName}, which deleting by id alone would silently trade for the default bus.
     */
    @Override
    public void delete(StackResource resource, String region) {
        switch (resource.getResourceType()) {
            case "AWS::Events::Rule" -> deleteRule(resource.getPhysicalId(),
                    resource.getAttributes() != null ? resource.getAttributes().get("EventBusName") : null,
                    region);
            case "AWS::Events::EventBus" -> deleteEventBusSafe(resource, region);
            default -> delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        switch (resourceType) {
            case "AWS::Events::Rule" -> deleteRule(physicalId, null, region);
            case "AWS::Events::EventBus" -> deleteEventBusSafe(physicalId, region);
            case "AWS::Events::EventBusPolicy" -> removeEventBusPolicySafe(physicalId, region);
            case "AWS::Events::ApiDestination" -> deleteApiDestinationSafe(physicalId, region);
            case "AWS::Events::Connection" -> deleteConnectionSafe(physicalId, region);
            default -> {
                // no other type reaches this provisioner
            }
        }
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, (resourceType, physicalId, region) -> {
            // An older debt can become the live rule under a different accepted bus alias.
            if (!"AWS::Events::Rule".equals(resourceType)
                    || !sameRuleBackend(physicalId, resource.getPhysicalId())) {
                delete(resourceType, physicalId, region);
            }
        });
    }

    @Override
    public UpdateCleanupResult completeDeleteCleanup(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    private void provisionRule(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight. The one an earlier update left behind goes
        // before this run touches a target, so a rollback never puts back a target the rule stopped
        // carrying two updates ago.
        r.getAttributes().remove(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR);
        Map<String, String> attributesBefore = new LinkedHashMap<>(r.getAttributes());
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        ObjectNode priorIdentity = null;
        if (ctx.isUpdate()) {
            priorIdentity = MAPPER.createObjectNode().put("physicalId", ctx.priorPhysicalId());
            for (String attribute : RULE_IDENTITY_ATTRIBUTES) {
                priorIdentity.put(attribute, r.getAttributes().get(attribute));
            }
        }
        // Name is createOnly, so an unnamed rule keeps its name across an UpdateStack: without that it
        // was given a fresh random name on every update, creating a second rule and leaving the first
        // behind with its targets. The prior name comes out of the prior physical id, which for a rule
        // on a custom bus also carries the bus.
        String explicitName = ctx.resolveOptional(props, "Name");
        String ruleName = explicitName != null && !explicitName.isBlank()
                ? explicitName
                : ruleNameOf(ctx.stablePhysicalName(null, r.getLogicalId(), 64, false));

        String busName = ctx.resolveOptional(props, "EventBusName");
        String description = ctx.resolveOptional(props, "Description");
        String roleArn = ctx.resolveOptional(props, "RoleArn");
        String scheduleExpression = ctx.resolveOptional(props, "ScheduleExpression");

        String eventPattern = props == null ? null
                : ctx.engine().resolveJsonAttribute(props.path("EventPattern"));

        String stateStr = ctx.resolveOptional(props, "State");
        RuleState state = "DISABLED".equals(stateStr) ? RuleState.DISABLED : RuleState.ENABLED;

        // Read before the rule exists, as CloudFormation refuses a target of the wrong type before it
        // touches the rule.
        List<Target> targets = declaredTargets(props, ctx);

        String physicalId = rulePhysicalId(ruleName, busName, ctx.accountId());
        String priorPhysicalId = ctx.priorPhysicalId();
        if (ctx.isUpdate()) {
            String priorBus = busNameOf(priorPhysicalId);
            priorPhysicalId = rulePhysicalId(ruleNameOf(priorPhysicalId),
                    priorBus != null ? priorBus : attributesBefore.get("EventBusName"), ctx.accountId());
        }
        boolean replaced = ctx.isUpdate() && !sameRuleBackend(physicalId, priorPhysicalId);
        boolean replacementPreexisting = replaced && eventBridgeService.ruleExists(ruleName, busName, ctx.region());
        Rule rule = eventBridgeService.putRule(ruleName, busName, eventPattern, scheduleExpression,
                state, description, roleArn, Map.of(), ctx.region());
        r.setPhysicalId(physicalId);
        r.getAttributes().put("Arn", rule.getArn());
        r.getAttributes().put("RuleName", ruleName);
        // The bus as the template gave it, name or ARN. The physical id carries it too; this copy is
        // what a delete reads for a rule saved before the physical id did.
        if (busName != null && !busName.isBlank()) {
            r.getAttributes().put("EventBusName", busName);
        } else {
            r.getAttributes().remove("EventBusName");
        }

        if (ctx.isUpdate()) {
            ReplacementCleanup.record(r, ctx.withPriorPhysicalId(priorPhysicalId), attributesBefore,
                    replaced, !replacementPreexisting);
        }
        try {
            if (ctx.isUpdate()) {
                snapshotTargetsBeforeUpdate(r, ruleName, busName, ctx.region(), priorIdentity);
            }
            if (!targets.isEmpty()) {
                eventBridgeService.putTargets(ruleName, busName, targets, ctx.region());
            }
            removeStaleTargets(ruleName, busName, targets, ctx.region());
        } catch (RuntimeException updateFailure) {
            restoreTargetsAfterFailedUpdate(r, updateFailure);
            throw updateFailure;
        }
    }

    /**
     * The rule's {@code Targets}, each carrying what PutTargets would set. An Fn::If that chooses the
     * whole list works, and AWS::NoValue is left out wherever it stands for a member, a list item or
     * an Fn::If branch, as CloudFormation leaves them out of the PutTargets call, while a literal ""
     * stays. Every member is read against the type the resource schema declares for it.
     */
    private List<Target> declaredTargets(JsonNode props, ProvisionContext ctx) {
        List<Target> targets = new ArrayList<>();
        if (props == null || !props.has("Targets")) {
            return targets;
        }
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(ctx.engine());
        JsonNode targetNodes = types.read("Targets", props.get("Targets"), TARGETS);
        types.finish();
        if (targetNodes == null || !targetNodes.isArray()) {
            return targets;
        }
        for (JsonNode resolved : targetNodes) {
            String targetId = JsonNodes.asText(resolved.path("Id"), null);
            String targetArn = JsonNodes.asText(resolved.path("Arn"), null);
            String input = JsonNodes.asText(resolved.path("Input"), null);
            String inputPath = JsonNodes.asText(resolved.path("InputPath"), null);
            if (targetId == null || targetArn == null) {
                continue;
            }
            Target target = new Target(targetId, targetArn, input, inputPath);
            target.setInputTransformer(InputTransformer.fromJson(resolved.path("InputTransformer")));
            JsonNode kinesisParamsNode = resolved.path("KinesisParameters");
            if (kinesisParamsNode.isObject()) {
                target.setKinesisParameters(MAPPER.convertValue(kinesisParamsNode, Target.KinesisParameters.class));
            }
            JsonNode httpParamsNode = resolved.path("HttpParameters");
            if (httpParamsNode.isObject()) {
                target.setHttpParameters(MAPPER.convertValue(httpParamsNode, HttpParameters.class));
            }
            JsonNode sqsParamsNode = resolved.path("SqsParameters");
            if (!sqsParamsNode.isMissingNode() && sqsParamsNode.isObject()) {
                String messageGroupId = JsonNodes.asText(sqsParamsNode.path("MessageGroupId"), null);
                if (messageGroupId != null) {
                    SqsParameters sqsParameters = new SqsParameters();
                    sqsParameters.setMessageGroupId(messageGroupId);
                    target.setSqsParameters(sqsParameters);
                }
            }
            JsonNode batchParamsNode = resolved.path("BatchParameters");
            if (!batchParamsNode.isMissingNode() && batchParamsNode.isObject()) {
                JsonNode arrayProperties = batchParamsNode.path("ArrayProperties");
                BatchParameters batchParameters = new BatchParameters();
                batchParameters.setJobDefinition(JsonNodes.asText(batchParamsNode.path("JobDefinition"), null));
                batchParameters.setJobName(JsonNodes.asText(batchParamsNode.path("JobName"), null));
                if (arrayProperties.isObject()) {
                    batchParameters.setArrayProperties(jsonObjectToMap(arrayProperties));
                }
                if (batchParamsNode.has("RetryStrategy")) {
                    batchParameters.setRetryStrategy(batchParamsNode.get("RetryStrategy"));
                }
                target.setBatchParameters(batchParameters);
            }
            target.setRoleArn(JsonNodes.asText(resolved.path("RoleArn"), null));
            JsonNode appSyncParamsNode = resolved.path("AppSyncParameters");
            if (appSyncParamsNode.isObject()) {
                target.setAppSyncParameters(MAPPER.convertValue(appSyncParamsNode, Target.AppSyncParameters.class));
            }
            JsonNode ecsParamsNode = resolved.path("EcsParameters");
            if (ecsParamsNode.isObject()) {
                target.setEcsParameters(MAPPER.convertValue(
                        ecsParametersInApiShape(ecsParamsNode), EcsParameters.class));
            }
            JsonNode retryPolicyNode = resolved.path("RetryPolicy");
            if (retryPolicyNode.isObject()) {
                target.setRetryPolicy(MAPPER.convertValue(retryPolicyNode, Target.RetryPolicy.class));
            }
            JsonNode deadLetterConfigNode = resolved.path("DeadLetterConfig");
            if (deadLetterConfigNode.isObject()) {
                target.setDeadLetterConfig(MAPPER.convertValue(deadLetterConfigNode, Target.DeadLetterConfig.class));
            }
            targets.add(target);
        }
        return targets;
    }

    /**
     * Records the targets the rule carries before this update reconciles them, so they can be put
     * back when the stack update fails: by {@link #restoreTargetsAfterFailedUpdate} when this
     * rule's own reconciliation is what failed, and by {@link #rollbackUpdate} when a later
     * resource is. Only taken on an update, because a create has nothing to restore to.
     *
     * <p>The rule name, its bus and the region travel with the targets because the rollback hook is
     * handed the stack resource alone, and those three are how targets are addressed.
     */
    private void snapshotTargetsBeforeUpdate(StackResource r, String ruleName, String busName, String region,
                                             ObjectNode priorIdentity) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("ruleName", ruleName);
        snapshot.put("busName", busName);
        snapshot.put("region", region);
        snapshot.set("identity", priorIdentity);
        snapshot.set("targets", MAPPER.valueToTree(
                eventBridgeService.listTargetsByRule(ruleName, busName, region)));
        r.getAttributes().put(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR, snapshot.toString());
    }

    /**
     * Puts the rule's targets back from the snapshot this update took, while the failure that
     * interrupted the reconciliation is on its way out of the provisioner. The snapshot is spent
     * here, so the rollback hook finds nothing left to act on for a rule already restored.
     *
     * <p>A restore that fails itself leaves the rule delivering to a set of targets nobody
     * recorded. Its reason goes on the resource under
     * {@link CfnRollback#UPDATE_ROLLBACK_FAILURE_ATTR}, which is what makes the stack report
     * UPDATE_ROLLBACK_FAILED naming this resource instead of a clean rollback, and it is attached
     * to the update failure as suppressed so neither is lost. The restore repeats the calls the
     * update just made, so it can come back carrying the very exception that interrupted the
     * update; suppressing a throwable under itself is rejected by the JDK, and that one is already
     * the failure being reported.
     */
    private void restoreTargetsAfterFailedUpdate(StackResource r, RuntimeException updateFailure) {
        String rawSnapshot = r.getAttributes().get(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR);
        try {
            if (rawSnapshot != null) {
                restoreSnapshottedTargets(r, MAPPER.readTree(rawSnapshot));
            } else {
                ReplacementCleanup.rollback(r, this::delete);
            }
        } catch (RuntimeException  restoreFailure) {
            if (restoreFailure != updateFailure) {
                updateFailure.addSuppressed(restoreFailure);
            }
            String reason = restoreFailure.getMessage() != null
                    ? restoreFailure.getMessage()
                    : restoreFailure.getClass().getSimpleName();
            LOG.errorv("Could not restore the targets of rule {0} after a failed update: {1}",
                    r.getPhysicalId(), reason);
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, reason);
        }
    }

    /**
     * An event bus update that failed after its tag snapshot may already have changed tags, so the
     * engine keeps that attempt for {@link #rollbackUpdate} instead of putting the previous resource
     * back over it. A failure before the snapshot changed nothing and is left to the engine.
     */
    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return ("AWS::Events::EventBus".equals(resource.getResourceType())
                && resource.getAttributes().containsKey(CfnRollback.EVENT_BUS_UPDATE_SNAPSHOT_ATTR))
                || ("AWS::Events::Rule".equals(resource.getResourceType())
                && (resource.getAttributes().containsKey(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR)
                    || ReplacementCleanup.hasRollbackState(resource)));
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        if (!"AWS::Events::Rule".equals(attempted.getResourceType())) {
            return;
        }
        ReplacementCleanup.mergeDisplaced(previous, attempted);
        String snapshot = attempted.getAttributes().get(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR);
        previous.getAttributes().remove(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR);
        if (snapshot != null && attempted.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)) {
            previous.getAttributes().put(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR, snapshot);
        }
    }

    /**
     * Puts the rule's targets back to what the snapshot holds and spends it. Exact rather than
     * additive: a target the failed update added is removed, and every snapshotted target is put
     * again, so one the update modified goes back to the configuration it was found with.
     *
     * <p>This is the hook for an update a <em>later</em> resource failed: this rule's own
     * reconciliation committed, so its snapshot is still unspent. When the rule's own
     * reconciliation is what failed, {@link #restoreTargetsAfterFailedUpdate} has already restored
     * it inside {@code provision} and spent the snapshot there, and a rule this run never touched
     * carries no snapshot at all, which is the false this returns so the stack keeps reporting that
     * rollback is not implemented rather than silently clearing its targets.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if ("AWS::Events::ApiDestination".equals(resource.getResourceType())) {
            return rollbackApiDestinationUpdate(resource);
        }
        if ("AWS::Events::EventBus".equals(resource.getResourceType())) {
            return rollbackEventBusUpdate(resource);
        }
        if ("AWS::Events::Connection".equals(resource.getResourceType())) {
            return rollbackConnectionUpdate(resource);
        }
        String rawSnapshot = resource.getAttributes().get(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR);
        if (rawSnapshot == null) {
            return "AWS::Events::Rule".equals(resource.getResourceType())
                    && ReplacementCleanup.rollback(resource, this::delete);
        }
        try {
            restoreSnapshottedTargets(resource, MAPPER.readTree(rawSnapshot));
        } catch (JacksonException unreadableSnapshot) {
            throw new IllegalStateException("Could not read the rule target snapshot for "
                    + resource.getLogicalId(), unreadableSnapshot);
        }
        return true;
    }

    private void restoreSnapshottedTargets(StackResource resource, JsonNode snapshot) {
        String ruleName = snapshotText(snapshot, "ruleName");
        String busName = snapshotText(snapshot, "busName");
        String region = JsonNodes.asText(snapshot.get("region"));
        List<Target> restored = MAPPER.convertValue(
                snapshot.path("targets"), new TypeReference<List<Target>>() { });
        Set<String> restoredIds = restored.stream().map(Target::getId).collect(Collectors.toSet());
        List<String> added = eventBridgeService.listTargetsByRule(ruleName, busName, region).stream()
                .map(Target::getId)
                .filter(id -> !restoredIds.contains(id))
                .toList();
        if (!added.isEmpty()) {
            eventBridgeService.removeTargets(ruleName, busName, added, region);
        }
        if (!restored.isEmpty()) {
            eventBridgeService.restoreAcceptedTargets(ruleName, busName, restored, region);
        }
        ReplacementCleanup.rollback(resource, this::delete);
        JsonNode identity = snapshot.path("identity");
        if (identity.isObject()) {
            resource.setPhysicalId(snapshotText(identity, "physicalId"));
            for (String attribute : RULE_IDENTITY_ATTRIBUTES) {
                String value = snapshotText(identity, attribute);
                if (value == null) {
                    resource.getAttributes().remove(attribute);
                } else {
                    resource.getAttributes().put(attribute, value);
                }
            }
        }
        resource.getAttributes().remove(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR);
    }

    /** A snapshotted string, or null when the rule carried none. */
    private static String snapshotText(JsonNode snapshot, String property) {
        JsonNode value = snapshot.get(property);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    /**
     * Drives the rule's targets to the template's desired state. PutTargets only upserts by id,
     * so a target dropped from the template stayed on the rule forever, still delivering events.
     * A template that declares no Targets at all means no targets, so the sweep runs either way.
     */
    private void removeStaleTargets(String ruleName, String busName, List<Target> desired, String region) {
        Set<String> desiredIds = desired.stream().map(Target::getId).collect(Collectors.toSet());
        List<String> stale = eventBridgeService.listTargetsByRule(ruleName, busName, region).stream()
                .map(Target::getId)
                .filter(id -> !desiredIds.contains(id))
                .toList();
        if (!stale.isEmpty()) {
            eventBridgeService.removeTargets(ruleName, busName, stale, region);
        }
    }

    /**
     * Provisions an {@code AWS::Events::EventBus} (a custom EventBridge event bus). Without this the
     * resource would fall through to the generic stub, which assigns a physical id but never registers
     * the bus with the EventBridge service, so any {@code AWS::Events::Rule} targeting the bus fails with
     * "Event bus ... does not exist.". Per the AWS spec, {@code Ref} returns the bus <em>name</em>
     * (not the ARN), so the physical id is the name; {@code Fn::GetAtt "Arn"} exposes the ARN.
     */
    private void provisionEventBus(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale
        r.getAttributes().remove(CfnRollback.EVENT_BUS_UPDATE_SNAPSHOT_ATTR);
        validateEventBusProperties(props);
        String existingBusName = ctx.isUpdate() ? ctx.priorPhysicalId() : null;
        String busName = ctx.resolveOptional(props, "Name");
        String eventSourceName = ctx.resolveOptional(props, "EventSourceName");
        boolean sameBus = existingBusName != null && existingBusName.equals(busName);
        if (eventSourceName != null || !sameBus) {
            validateEventBusName(busName, eventSourceName);
        }
        if (sameBus) {
            eventSourceName = busName.indexOf('/') >= 0 ? busName : null;
        }
        if (existingBusName != null && !existingBusName.equals(busName)) {
            throw new AwsException("ValidationError",
                    "Updating EventBus Name requires resource replacement, which is not supported.", 400);
        }
        String description = ctx.resolveOptional(props, "Description");
        if (description != null && description.length() > 512) {
            throw new AwsException("ValidationError",
                    "AWS::Events::EventBus Description must not exceed 512 characters.", 400);
        }
        Map<String, String> tags = parseEventBusTags(props != null ? props.get("Tags") : null, ctx);
        JsonNode policy = resolveEventBusPolicy(props, ctx);
        if (eventSourceName != null && !policy.isNull()) {
            throw new AwsException("ValidationError",
                    "AWS::Events::EventBus Policy is not supported on a partner event bus.", 400);
        }

        EventBus bus;
        boolean createdBus = false;
        try {
            bus = eventBridgeService.createEventBus(busName, eventSourceName, description, tags, ctx.region());
            createdBus = true;
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        } catch (AwsException e) {
            boolean stackAlreadyOwnsBus = existingBusName != null && existingBusName.equals(busName);
            if (!stackAlreadyOwnsBus || !"ResourceAlreadyExistsException".equals(e.getErrorCode())) {
                throw e;
            }
            bus = eventBridgeService.describeEventBus(busName, ctx.region());
            // A missing created-time means ownership was never tracked, not that it changed: stacks
            // provisioned before this attribute existed are restored without it. Refusing there would
            // wedge every later UpdateStack, including no-op ones. Only a recorded time that actually
            // disagrees means the bus was recreated out of band and belongs to its new owner.
            String existingCreatedTime = r.getAttributes().get(EVENT_BUS_CREATED_TIME_ATTR);
            String actualCreatedTime = eventBusCreatedTime(bus);
            if (existingCreatedTime != null && !existingCreatedTime.equals(actualCreatedTime)) {
                r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
                throw e;
            }
            validateEventBusMutablePropertiesUnchanged(r, bus, description, policy);
            updateEventBusTags(r, bus, tags, ctx.region());
        }

        // Record identity before applying the policy: rollbackCreatedResources skips any resource
        // whose physicalId is still null, so a putPermission failure after the bus exists would
        // otherwise orphan it with no way for rollback to find it.
        r.setPhysicalId(busName);              // Ref → EventBus name (AWS-faithful)
        r.getAttributes().put("Arn", bus.getArn());
        r.getAttributes().put("Name", busName);
        r.getAttributes().put(EVENT_BUS_CREATED_TIME_ATTR, eventBusCreatedTime(bus));
        recordEventBusManagedTagKeys(r, tags.keySet());
        recordEventBusManagedPolicy(r, policy);

        // Apply an optional inline resource policy only during creation. Updating it is rejected by
        // validateEventBusMutablePropertiesUnchanged until stack updates can roll back live resource
        // mutations transactionally.
        if (createdBus && !policy.isNull()) {
            eventBridgeService.putPermission(busName, null, null, null, null, policy.toString(), ctx.region());
        }
    }

    private void validateEventBusProperties(JsonNode props) {
        if (props == null || props.isNull()) {
            return;
        }
        if (!props.isObject()) {
            throw new AwsException("ValidationError",
                    "AWS::Events::EventBus Properties must be an object.", 400);
        }
        List<String> unsupported = new ArrayList<>();
        props.propertyNames().iterator().forEachRemaining(name -> {
            if (!EVENT_BUS_SUPPORTED_PROPERTIES.contains(name)) {
                unsupported.add(name);
            }
        });
        if (!unsupported.isEmpty()) {
            Collections.sort(unsupported);
            throw new AwsException("ValidationError",
                    "Unsupported AWS::Events::EventBus properties: "
                            + String.join(", ", unsupported), 400);
        }
    }

    private void validateEventBusName(String busName, String eventSourceName) {
        if (busName == null || busName.isBlank()) {
            throw new AwsException("ValidationError",
                    "Name is required for AWS::Events::EventBus.", 400);
        }
        if (eventSourceName != null) {
            if (eventSourceName.length() > 256
                    || !EventBridgeService.PARTNER_EVENT_SOURCE_NAME.matcher(eventSourceName).matches()) {
                throw new AwsException("ValidationError",
                        "Invalid AWS::Events::EventBus EventSourceName: " + eventSourceName, 400);
            }
            if (!eventSourceName.equals(busName)) {
                throw new AwsException("ValidationError",
                        "AWS::Events::EventBus Name must match EventSourceName: " + eventSourceName, 400);
            }
            return;
        }
        if (busName.length() > 256
                || !busName.matches("[.\\-_A-Za-z0-9]+")
                || "default".equals(busName)) {
            throw new AwsException("ValidationError",
                    "Invalid custom event bus Name: " + busName, 400);
        }
    }

    private Map<String, String> parseEventBusTags(JsonNode tagsNode, ProvisionContext ctx) {
        if (tagsNode == null || tagsNode.isNull()) {
            return Map.of();
        }
        JsonNode resolvedTags = ctx.engine().resolveNode(tagsNode);
        if (!resolvedTags.isArray()) {
            throw new AwsException("ValidationError",
                    "AWS::Events::EventBus Tags must be an array.", 400);
        }
        if (resolvedTags.size() > 50) {
            throw new AwsException("ValidationError",
                    "AWS::Events::EventBus supports at most 50 tags.", 400);
        }
        Map<String, String> tags = new LinkedHashMap<>();
        for (JsonNode entry : resolvedTags) {
            if (!entry.isObject()) {
                throw new AwsException("ValidationError",
                        "Each AWS::Events::EventBus tag must be an object.", 400);
            }
            String key = JsonNodes.asText(entry.path("Key"), null);
            String value = JsonNodes.asText(entry.path("Value"), null);
            if (key == null || key.isEmpty() || key.length() > 128) {
                throw new AwsException("ValidationError",
                        "Event bus tag Key must contain 1 to 128 characters.", 400);
            }
            if (key.regionMatches(true, 0, "aws:", 0, 4)) {
                throw new AwsException("ValidationError",
                        "Event bus tag Key must not use the reserved aws: prefix.", 400);
            }
            if (!EVENT_BUS_TAG_PATTERN.matcher(key).matches()) {
                throw new AwsException("ValidationError",
                        "Event bus tag Key contains unsupported characters.", 400);
            }
            if (value == null || value.length() > 256) {
                throw new AwsException("ValidationError",
                        "Event bus tag Value must contain at most 256 characters.", 400);
            }
            if (!EVENT_BUS_TAG_PATTERN.matcher(value).matches()) {
                throw new AwsException("ValidationError",
                        "Event bus tag Value contains unsupported characters.", 400);
            }
            if (tags.putIfAbsent(key, value) != null) {
                throw new AwsException("ValidationError",
                        "Duplicate event bus tag Key: " + key, 400);
            }
        }
        return tags;
    }

    private void validateEventBusMutablePropertiesUnchanged(
            StackResource resource, EventBus bus, String requestedDescription, JsonNode requestedPolicy) {
        if (!Objects.equals(bus.getDescription(), requestedDescription)) {
            throw unsupportedEventBusMutableUpdate();
        }

        String managedPolicy = resource.getAttributes().get(EVENT_BUS_MANAGED_POLICY_ATTR);
        JsonNode policyToCompare = managedPolicy != null
                ? parseEventBusPolicy(managedPolicy, "stored CloudFormation metadata")
                : parseEventBusPolicy(bus.getPolicy(), "the existing event bus");
        if (managedPolicy != null || !requestedPolicy.isNull()) {
            if (!policyToCompare.equals(requestedPolicy)) {
                throw unsupportedEventBusMutableUpdate();
            }
        }
    }

    private JsonNode resolveEventBusPolicy(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("Policy") || props.get("Policy").isNull()) {
            return JsonNodeFactory.instance.nullNode();
        }
        JsonNode policy = ctx.engine().resolveNode(props.get("Policy"));
        if (policy == null || policy.isNull() || policy.isMissingNode()) {
            return JsonNodeFactory.instance.nullNode();
        }
        if (policy.isString()) {
            try {
                policy = MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(policy.stringValue(null));
            } catch (JacksonException e) {
                throw new AwsException("ValidationError", "EventBus Policy must contain valid JSON.", 400);
            }
        }
        if (policy == null || !policy.isObject()) {
            throw new AwsException("ValidationError", "EventBus Policy must resolve to a JSON object.", 400);
        }
        return policy;
    }

    private JsonNode parseEventBusPolicy(String policy, String source) {
        if (policy == null) {
            return JsonNodeFactory.instance.nullNode();
        }
        try {
            JsonNode parsed = MAPPER.readTree(policy);
            // Older stacks stored string policies with an extra layer of JSON quoting.
            if (parsed != null && parsed.isString()) {
                parsed = MAPPER.readTree(parsed.stringValue(null));
            }
            return parsed != null ? parsed : JsonNodeFactory.instance.nullNode();
        } catch (Exception e) {
            throw new AwsException("InternalFailure",
                    "Invalid EventBus policy in " + source + ": " + e.getMessage(), 500);
        }
    }

    private void recordEventBusManagedPolicy(StackResource resource, JsonNode policy) {
        try {
            resource.getAttributes().put(EVENT_BUS_MANAGED_POLICY_ATTR,
                    MAPPER.writeValueAsString(policy));
        } catch (Exception e) {
            throw new AwsException("InternalFailure",
                    "Failed to store EventBus managed-policy metadata: " + e.getMessage(), 500);
        }
    }

    private AwsException unsupportedEventBusMutableUpdate() {
        return new AwsException("ValidationError",
                "Updating AWS::Events::EventBus Description or Policy is not supported "
                        + "until transactional rollback is available.", 400);
    }

    /**
     * Drives the tags of the bus the stack already owns to the template's, as AWS's update handler
     * does: a key the stack set and the template dropped is untagged, and a tag added outside the
     * stack stays. A bus provisioned before its keys were tracked has none to drop. The tags of the
     * keys this touches are recorded first, so {@link #rollbackUpdate} can put them back.
     */
    private void updateEventBusTags(StackResource r, EventBus bus, Map<String, String> tags, String region) {
        Set<String> managedKeys = eventBusManagedTagKeys(r);
        Set<String> touchedKeys = new HashSet<>(managedKeys);
        touchedKeys.addAll(tags.keySet());
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("arn", bus.getArn());
        snapshot.put("managedTagKeys", r.getAttributes().get(EVENT_BUS_MANAGED_TAG_KEYS_ATTR));
        CfnRollback.putTagSnapshot(snapshot, touchedKeys, bus.getTags());
        r.getAttributes().put(CfnRollback.EVENT_BUS_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
        reconcileEventBusTags(bus.getArn(), managedKeys, tags, region);
    }

    /**
     * Puts the managed tags and tracked keys the bus had before the failed update back, and spends
     * the snapshot. A bus this update did not reach carries no snapshot, which is the false that
     * keeps the stack reporting that rollback is not implemented.
     */
    private boolean rollbackEventBusUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.EVENT_BUS_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        reconcileEventBusTags(JsonNodes.asText(snapshot.path("arn")), CfnRollback.snapshotTagKeys(snapshot),
                CfnRollback.snapshotTags(snapshot), JsonNodes.asText(snapshot.path("region")));
        String managedTagKeys = snapshotText(snapshot, "managedTagKeys");
        if (managedTagKeys == null) {
            resource.getAttributes().remove(EVENT_BUS_MANAGED_TAG_KEYS_ATTR);
        } else {
            resource.getAttributes().put(EVENT_BUS_MANAGED_TAG_KEYS_ATTR, managedTagKeys);
        }
        resource.getAttributes().remove(CfnRollback.EVENT_BUS_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    /**
     * Applies {@code desired} and removes the {@code managedKeys} it does not hold, so a tag added
     * outside the stack stays.
     */
    private void reconcileEventBusTags(String arn, Collection<String> managedKeys, Map<String, String> desired,
                                       String region) {
        CfnRollback.reconcileTags(managedKeys, desired,
                dropped -> eventBridgeService.untagResource(arn, dropped, region),
                tags -> eventBridgeService.tagResource(arn, tags, region));
    }

    private Set<String> eventBusManagedTagKeys(StackResource resource) {
        String value = resource.getAttributes().get(EVENT_BUS_MANAGED_TAG_KEYS_ATTR);
        if (value == null || value.isBlank()) {
            return Set.of();
        }
        try {
            JsonNode keys = MAPPER.readTree(value);
            if (!keys.isArray()) {
                throw new IllegalArgumentException("managed tag keys are not an array");
            }
            Set<String> result = new HashSet<>();
            keys.forEach(key -> result.add(JsonNodes.asText(key)));
            return result;
        } catch (Exception e) {
            throw new AwsException("InternalFailure",
                    "Invalid stored EventBus managed-tag metadata: " + e.getMessage(), 500);
        }
    }

    private void recordEventBusManagedTagKeys(StackResource resource, Set<String> keys) {
        try {
            resource.getAttributes().put(
                    EVENT_BUS_MANAGED_TAG_KEYS_ATTR,
                    MAPPER.writeValueAsString(new TreeSet<>(keys)));
        } catch (Exception e) {
            throw new AwsException("InternalFailure",
                    "Failed to store EventBus managed-tag metadata: " + e.getMessage(), 500);
        }
    }

    private String eventBusCreatedTime(EventBus bus) {
        return bus.getCreatedTime() != null ? bus.getCreatedTime().toString() : "";
    }

    /**
     * The physical id CloudFormation gives a rule, which is also what its {@code Ref} returns: the
     * rule name for a rule on the default event bus, and {@code <event bus name>|<rule name>} for a
     * rule on a custom bus. An event bus given by ARN counts by its name when it is in the stack's own
     * account, so the default bus given by ARN still yields the bare rule name; a bus in another
     * account keeps its ARN, {@code <event bus ARN>|<rule name>}. This is the format of AWS's resource
     * provider for the type. EventBridge's own operations take the rule name and the bus separately,
     * so a caller splits the value at the {@code |}.
     */
    private static String rulePhysicalId(String ruleName, String busNameOrArn, String stackAccountId) {
        if (busNameOrArn == null || busNameOrArn.isBlank() || DEFAULT_EVENT_BUS.equals(busNameOrArn)) {
            return ruleName;
        }
        String busResource = AwsArnUtils.resourceIfArnFor(busNameOrArn, "events").orElse(null);
        if (busResource != null && busResource.startsWith(EVENT_BUS_RESOURCE_PREFIX)
                && AwsArnUtils.parse(busNameOrArn).accountId().equals(stackAccountId)) {
            String busName = busResource.substring(EVENT_BUS_RESOURCE_PREFIX.length());
            return DEFAULT_EVENT_BUS.equals(busName) ? ruleName : busName + RULE_ID_SEPARATOR + ruleName;
        }
        return busNameOrArn + RULE_ID_SEPARATOR + ruleName;
    }

    private static boolean sameRuleBackend(String first, String second) {
        return first != null && second != null && ruleNameOf(first).equals(ruleNameOf(second))
                && EventBridgeService.resolvedBusName(busNameOf(first))
                        .equals(EventBridgeService.resolvedBusName(busNameOf(second)));
    }

    /** The rule name a rule's physical id carries: all of it, or what follows its custom bus. */
    private static String ruleNameOf(String physicalId) {
        int separator = physicalId.indexOf(RULE_ID_SEPARATOR);
        return separator < 0 ? physicalId : physicalId.substring(separator + 1);
    }

    /** The custom bus, by name or ARN, a rule's physical id carries, or null for the default bus. */
    private static String busNameOf(String physicalId) {
        int separator = physicalId.indexOf(RULE_ID_SEPARATOR);
        return separator < 0 ? null : physicalId.substring(0, separator);
    }

    /**
     * Deletes the rule a physical id names, on the bus the id carries. A rule saved before the id
     * carried its custom bus has only the rule name there; {@code storedBus}, the bus it stored at
     * creation, then says where it lives.
     */
    private void deleteRule(String physicalId, String storedBus, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        String busName = busNameOf(physicalId);
        deleteEventBridgeRuleSafe(ruleNameOf(physicalId), busName != null ? busName : storedBus, region);
    }

    private void deleteEventBridgeRuleSafe(String ruleName, String busName, String region) {
        try {
            if (!eventBridgeService.ruleExists(ruleName, busName, region)) {
                LOG.debugv("EventBridge rule already gone, treating as deleted: {0}", ruleName);
                return;
            }
            // Remove all targets before deleting the rule (busName scopes the lookup to the rule's bus).
            List<Target> targets = eventBridgeService.listTargetsByRule(ruleName, busName, region);
            if (!targets.isEmpty()) {
                List<String> targetIds = targets.stream().map(Target::getId).toList();
                eventBridgeService.removeTargets(ruleName, busName, targetIds, region);
            }
            eventBridgeService.deleteRule(ruleName, busName, region);
        } catch (AwsException e) {
            // An already-deleted rule is the one failure that genuinely means "done". Anything else
            // is a real error worth surfacing rather than hiding behind a debug line.
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("EventBridge rule already gone, treating as deleted: {0}", ruleName);
        } catch (Exception e) {
            throw new AwsException("InternalFailure",
                    "Could not delete EventBridge rule " + ruleName + ": " + e.getMessage(), 500);
        }
    }

    private void deleteEventBusSafe(String busName, String region) {
        try {
            eventBridgeService.deleteEventBus(busName, region);
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Event bus already gone, treating as deleted: {0}", busName);
        }
    }

    private void deleteEventBusSafe(StackResource resource, String region) {
        String busName = resource.getPhysicalId();
        EventBus bus;
        try {
            bus = eventBridgeService.describeEventBus(busName, region);
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                LOG.debugv("Event bus already gone, treating as deleted: {0}", busName);
                return;
            }
            throw e;
        }

        // A missing attribute means ownership was never tracked, not that it changed: stacks
        // provisioned before this attribute existed are restored from cloudformation-stacks.json
        // without it. Refusing there would leave every such stack permanently in DELETE_FAILED, so
        // fall back to the pre-tracking behaviour of deleting what the stack recorded it created.
        String expectedCreatedTime = resource.getAttributes().get(EVENT_BUS_CREATED_TIME_ATTR);
        if (expectedCreatedTime != null && !expectedCreatedTime.equals(eventBusCreatedTime(bus))) {
            throw new AwsException("ValidationError",
                    "EventBus ownership changed; refusing to delete: " + busName, 400);
        }
        deleteEventBusSafe(busName, region);
    }


    private void provisionEventBusPolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        String busName = ctx.resolveOrDefault(props, "EventBusName", "default");
        String statementId = ctx.resolveOptional(props, "StatementId");
        if (statementId == null || statementId.isBlank()) {
            throw new AwsException("ValidationException", "EventBusPolicy StatementId is required.", 400);
        }
        validateStatementId(statementId);

        if (props != null && props.has("Statement") && props.get("Statement").isObject()) {
            // Statement form: merge the full statement into the bus policy, keyed by Sid,
            // so multiple EventBusPolicy resources on the same bus coexist.
            try {
                ObjectNode statement = (ObjectNode) ctx.engine().resolveNode(props.get("Statement")).deepCopy();
                statement.put("Sid", statementId);

                EventBus bus = eventBridgeService.describeEventBus(busName, ctx.region());
                ObjectNode policy;
                String current = bus.getPolicy();
                if (current != null && !current.isBlank()) {
                    policy = (ObjectNode) MAPPER.readTree(current);
                } else {
                    policy = MAPPER.createObjectNode();
                    policy.put("Version", "2012-10-17");
                    policy.putArray("Statement");
                }
                ArrayNode statements = policy.withArray("Statement");
                for (int i = 0; i < statements.size(); i++) {
                    if (statementId.equals(JsonNodes.asText(statements.get(i).path("Sid"), null))) {
                        statements.remove(i);
                        break;
                    }
                }
                statements.add(statement);
                eventBridgeService.putPermission(busName, null, null, statementId, null,
                        MAPPER.writeValueAsString(policy), ctx.region());
            } catch (AwsException e) {
                throw e;
            } catch (Exception e) {
                throw new AwsException("ValidationException",
                        "Invalid EventBusPolicy Statement: " + e.getMessage(), 400);
            }
            r.setPhysicalId(busName + "|" + statementId);
            return;
        }

        // Individual form: Action + Principal (+ optional Condition {Type, Key, Value}).
        String action = ctx.resolveOptional(props, "Action");
        String principal = ctx.resolveOptional(props, "Principal");
        String conditionJson = null;
        if (props != null && props.has("Condition") && !props.get("Condition").isNull()) {
            JsonNode c = ctx.engine().resolveNode(props.get("Condition"));
            String type = JsonNodes.asText(c.path("Type"), null);
            String key = JsonNodes.asText(c.path("Key"), null);
            String value = JsonNodes.asText(c.path("Value"), null);
            if (type != null && key != null && value != null) {
                ObjectNode condition = MAPPER.createObjectNode();
                condition.set(type, MAPPER.createObjectNode().put(key, value));
                conditionJson = condition.toString();
            }
        }
        eventBridgeService.putPermission(busName, action, principal, statementId, conditionJson, null, ctx.region());

        r.setPhysicalId(busName + "|" + statementId);
    }

    /**
     * Holds a policy statement id to what the registry schema for {@code AWS::Events::EventBusPolicy}
     * models: {@code [a-zA-Z0-9-_]+}, 1 to 64 characters. Rejecting here is parity first, since AWS
     * refuses the same values, and it also keeps the physical id unambiguous: the id this
     * provisioner assigns is {@code <bus name>|<statement id>}, and neither the modeled bus-name
     * pattern nor this one admits the separator, so {@link #removeEventBusPolicySafe} can always
     * split it back into the pair it was built from.
     */
    private void validateStatementId(String statementId) {
        if (statementId.length() > STATEMENT_ID_MAX_LENGTH
                || !STATEMENT_ID_PATTERN.matcher(statementId).matches()) {
            throw new AwsException("ValidationException",
                    "Invalid EventBusPolicy StatementId: " + statementId, 400);
        }
    }

    private void removeEventBusPolicySafe(String physicalId, String region) {
        int sep = physicalId.lastIndexOf('|');
        String busName = sep >= 0 ? physicalId.substring(0, sep) : "default";
        String statementId = sep >= 0 ? physicalId.substring(sep + 1) : physicalId;
        // Only an already-gone bus or statement means "done"; RemovePermission raises
        // ResourceNotFoundException for both. Anything else is a real failure and must reach the
        // stack as DELETE_FAILED rather than being logged away, which is what the previous
        // catch-all did: the statement stayed on the bus and the stack still reported deleted.
        CfnDeletes.safeDelete("Event bus policy statement", physicalId,
                () -> eventBridgeService.removePermission(busName, statementId, false, region),
                "ResourceNotFoundException");
    }

    private void provisionApiDestination(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = ctx.stablePhysicalName(
                ctx.resolveOptional(props, "Name"), r.getLogicalId(), 64, false);
        if (ctx.isUpdate() && ctx.priorPhysicalId() != null && !ctx.priorPhysicalId().equals(name)) {
            throw new AwsException("ValidationError",
                    "Updating ApiDestination Name requires resource replacement, which is not supported.", 400);
        }

        String connectionArn = ctx.resolveOptional(props, "ConnectionArn");
        String invocationEndpoint = ctx.resolveOptional(props, "InvocationEndpoint");
        String httpMethod = ctx.resolveOptional(props, "HttpMethod");
        String description = ctx.resolveOptional(props, "Description");
        Integer rateLimit = null;
        if (props != null && props.has("InvocationRateLimitPerSecond") && !props.get("InvocationRateLimitPerSecond").isNull()) {
            rateLimit = JsonNodes.asInt(props.get("InvocationRateLimitPerSecond"), 0);
        }

        // A snapshot describes the update in flight; one an earlier update left behind is stale
        r.getAttributes().remove(CfnRollback.API_DESTINATION_UPDATE_SNAPSHOT_ATTR);
        ApiDestination destination;
        if (ctx.reusesPriorEntity(name)) {
            snapshotApiDestinationBeforeUpdate(r, eventBridgeService.describeApiDestination(name, ctx.region()),
                    ctx.region());
            destination = eventBridgeService.updateApiDestination(
                    name, description, connectionArn, invocationEndpoint, httpMethod, rateLimit, ctx.region());
        } else {
            destination = eventBridgeService.createApiDestination(
                    name, description, connectionArn, invocationEndpoint, httpMethod, rateLimit, ctx.region());
        }

        r.setPhysicalId(name);
        String arn = destination.getArn();
        r.getAttributes().put("Arn", arn);
        String arnForPolicy = arn;
        int lastSlash = arn.lastIndexOf('/');
        int secondLastSlash = arn.lastIndexOf('/', lastSlash - 1);
        if (secondLastSlash >= 0 && lastSlash > secondLastSlash) {
            arnForPolicy = arn.substring(0, lastSlash);
        }
        r.getAttributes().put("ArnForPolicy", arnForPolicy);
        r.getAttributes().put("Name", name);
    }

    private void snapshotApiDestinationBeforeUpdate(StackResource r, ApiDestination current, String region) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("name", current.getName());
        snapshot.put("description", current.getDescription());
        snapshot.put("connectionArn", current.getConnectionArn());
        snapshot.put("invocationEndpoint", current.getInvocationEndpoint());
        snapshot.put("httpMethod", current.getHttpMethod());
        if (current.getInvocationRateLimitPerSecond() != null) {
            snapshot.put("invocationRateLimitPerSecond", current.getInvocationRateLimitPerSecond());
        }
        r.getAttributes().put(CfnRollback.API_DESTINATION_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    // The snapshot is spent only once the restore succeeded: a restore that throws leaves it for the next attempt
    private boolean rollbackApiDestinationUpdate(StackResource resource) {
        String raw = resource.getAttributes().get(CfnRollback.API_DESTINATION_UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return false;
        }
        JsonNode snapshot;
        try {
            snapshot = MAPPER.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the API destination update snapshot for "
                    + resource.getLogicalId(), e);
        }
        eventBridgeService.restoreApiDestination(JsonNodes.asText(snapshot.path("name")),
                snapshotText(snapshot, "description"),
                snapshotText(snapshot, "connectionArn"),
                snapshotText(snapshot, "invocationEndpoint"),
                snapshotText(snapshot, "httpMethod"),
                snapshot.hasNonNull("invocationRateLimitPerSecond")
                        ? JsonNodes.asInt(snapshot.get("invocationRateLimitPerSecond"), 0) : null,
                JsonNodes.asText(snapshot.path("region")));
        resource.getAttributes().remove(CfnRollback.API_DESTINATION_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    private void deleteApiDestinationSafe(String name, String region) {
        CfnDeletes.safeDelete("EventBridge API destination", name,
                () -> eventBridgeService.deleteApiDestination(name, region),
                "ResourceNotFoundException");
    }

    /**
     * {@code AWS::Events::Connection}: {@code Ref} is the connection name, {@code Fn::GetAtt} gives
     * {@code Arn} and {@code SecretArn}. An update changes the supplied properties in place, and a
     * template that drops {@code InvocationConnectivityParameters} or {@code KmsKeyIdentifier}
     * clears it. A dropped {@code Description} stays as it is and an empty one clears it. These
     * follow what a real AWS account does, checked against a stack. EventBridge's UpdateConnection leaves an omitted
     * {@code AuthorizationType} or {@code AuthParameters} as it is, so dropping one is refused rather
     * than left silently stale, and a different name is a replacement, refused too. The properties are
     * read as the resource handler reads them, so an {@code ApiKeyAuthParameters} without its
     * {@code ApiKeyValue} fails the resource. A connection an older Floci stubbed names nothing that
     * exists, so an update creates it.
     */
    private void provisionConnection(StackResource r, JsonNode template, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale, and
        // a check below that refuses this update would otherwise leave it for the rollback to restore
        r.getAttributes().remove(CfnRollback.CONNECTION_UPDATE_SNAPSHOT_ATTR);
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        boolean updating = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), attributesBefore);
        Set<String> cleared = new HashSet<>();
        if (updating) {
            for (String dropped : ctx.changes(CONNECTION, template).dropped()) {
                if (CONNECTION_REFUSED_DROPS.contains(dropped)) {
                    throw new AwsException("ValidationError", "Removing " + dropped
                            + " from a Connection is not supported: EventBridge keeps the value it has.", 400);
                }
                if (CONNECTION_CLEARED_DROPS.contains(dropped)) {
                    cleared.add(dropped);
                }
            }
        }
        JsonNode props = new CfnPropertyTypes.HandlerReader(ctx.engine()).read(CONNECTION, template);
        String name = ctx.stablePhysicalName(
                ctx.resolveOptional(props, "Name"), r.getLogicalId(), 64, false);
        if (updating && ctx.priorPhysicalId() != null && !ctx.priorPhysicalId().equals(name)) {
            throw new AwsException("ValidationError",
                    "Updating Connection Name requires resource replacement, which is not supported.", 400);
        }

        String description = ctx.resolveOptional(props, "Description");
        String authorizationType = ctx.resolveOptional(props, "AuthorizationType");
        String authParameters = resolvedObjectAsJson(props, "AuthParameters", ctx);
        String connectivityParameters = resolvedObjectAsJson(props, "InvocationConnectivityParameters", ctx);
        String kmsKeyIdentifier = ctx.resolveOptional(props, "KmsKeyIdentifier");

        Connection connection;
        if (updating && ctx.reusesPriorEntity(name)) {
            snapshotConnectionBeforeUpdate(r, eventBridgeService.describeConnection(name, ctx.region()),
                    ctx.region());
            connection = eventBridgeService.updateConnection(name, description, authorizationType,
                    authParameters, connectivityParameters, kmsKeyIdentifier, cleared, ctx.region());
        } else {
            connection = eventBridgeService.createConnection(name, description, authorizationType,
                    authParameters, connectivityParameters, kmsKeyIdentifier, ctx.region());
        }

        r.setPhysicalId(name);
        String arn = connection.getConnectionArn();
        r.getAttributes().put("Arn", arn);
        // The ARN EventBridge allows in a policy is the one without the trailing id: connection/<name>
        r.getAttributes().put("ArnForPolicy", arn.substring(0, arn.lastIndexOf('/')));
        r.getAttributes().put("SecretArn", connection.getSecretArn());
        r.getAttributes().put("Name", name);
    }

    /**
     * A nested object property with its intrinsics resolved, as the JSON text EventBridge stores;
     * null when the property is absent or empty, which the service reads as "not supplied".
     */
    private static String resolvedObjectAsJson(JsonNode props, String name, ProvisionContext ctx) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get(name));
        return resolved != null && resolved.isObject() && !resolved.isEmpty() ? resolved.toString() : null;
    }

    private void snapshotConnectionBeforeUpdate(StackResource r, Connection current, String region) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("name", current.getName());
        snapshot.put("description", current.getDescription());
        snapshot.put("authorizationType", current.getAuthorizationType());
        snapshot.put("authParameters", current.getAuthParameters());
        snapshot.put("invocationConnectivityParameters", current.getInvocationConnectivityParameters());
        snapshot.put("kmsKeyIdentifier", current.getKmsKeyIdentifier());
        snapshot.put("connectionState",
                current.getConnectionState() == null ? null : current.getConnectionState().name());
        snapshot.put("stateReason", current.getStateReason());
        snapshot.put("lastModifiedTime",
                current.getLastModifiedTime() == null ? null : current.getLastModifiedTime().toString());
        snapshot.put("lastAuthorizedTime",
                current.getLastAuthorizedTime() == null ? null : current.getLastAuthorizedTime().toString());
        r.getAttributes().put(CfnRollback.CONNECTION_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    // The snapshot is spent only once the restore succeeded: a restore that throws leaves it for the next attempt
    private boolean rollbackConnectionUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.CONNECTION_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        Connection previous = new Connection();
        previous.setName(JsonNodes.asText(snapshot.path("name")));
        previous.setDescription(snapshotText(snapshot, "description"));
        previous.setAuthorizationType(snapshotText(snapshot, "authorizationType"));
        previous.setAuthParameters(snapshotText(snapshot, "authParameters"));
        previous.setInvocationConnectivityParameters(snapshotText(snapshot, "invocationConnectivityParameters"));
        previous.setKmsKeyIdentifier(snapshotText(snapshot, "kmsKeyIdentifier"));
        String state = snapshotText(snapshot, "connectionState");
        previous.setConnectionState(state == null ? null : ConnectionState.valueOf(state));
        previous.setStateReason(snapshotText(snapshot, "stateReason"));
        String modified = snapshotText(snapshot, "lastModifiedTime");
        previous.setLastModifiedTime(modified == null ? null : Instant.parse(modified));
        String authorized = snapshotText(snapshot, "lastAuthorizedTime");
        previous.setLastAuthorizedTime(authorized == null ? null : Instant.parse(authorized));
        eventBridgeService.restoreConnection(previous, JsonNodes.asText(snapshot.path("region")));
        resource.getAttributes().remove(CfnRollback.CONNECTION_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    private void deleteConnectionSafe(String name, String region) {
        CfnDeletes.safeDelete("EventBridge connection", name,
                () -> eventBridgeService.deleteConnection(name, region),
                "ResourceNotFoundException");
    }

    /**
     * A template's {@code EcsParameters} in the shape PutTargets takes. The resource schema
     * capitalizes members the EventBridge API spells in camel case ({@code AwsVpcConfiguration},
     * the placement and capacity provider items) and names two lists differently
     * ({@code PlacementStrategies}, {@code TagList}); the rest is the same.
     */
    private static ObjectNode ecsParametersInApiShape(JsonNode template) {
        ObjectNode api = (ObjectNode) template.deepCopy();
        rename(api, "PlacementStrategies", "PlacementStrategy");
        rename(api, "TagList", "Tags");
        if (api.get("NetworkConfiguration") instanceof ObjectNode network) {
            rename(network, "AwsVpcConfiguration", "awsvpcConfiguration");
        }
        renameInItems(api.get("PlacementStrategy"), Map.of("Type", "type", "Field", "field"));
        renameInItems(api.get("PlacementConstraints"), Map.of("Type", "type", "Expression", "expression"));
        renameInItems(api.get("CapacityProviderStrategy"),
                Map.of("CapacityProvider", "capacityProvider", "Weight", "weight", "Base", "base"));
        return api;
    }

    private static void renameInItems(JsonNode items, Map<String, String> names) {
        if (items == null || !items.isArray()) {
            return;
        }
        for (JsonNode item : items) {
            if (item instanceof ObjectNode object) {
                names.forEach((from, to) -> rename(object, from, to));
            }
        }
    }

    private static void rename(ObjectNode node, String from, String to) {
        JsonNode value = node.remove(from);
        if (value != null) {
            node.set(to, value);
        }
    }

    /** Copied from the monolith: the shared original serves six other callers and stays there. */
    private Map<String, Object> jsonObjectToMap(JsonNode node) {
        Map<String, Object> out = new LinkedHashMap<>();
        node.properties().iterator().forEachRemaining(e -> out.put(e.getKey(), jsonNodeToValue(e.getValue())));
        return out;
    }

    private Object jsonNodeToValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isObject()) {
            return jsonObjectToMap(node);
        }
        if (node.isArray()) {
            List<Object> values = new ArrayList<>();
            node.forEach(v -> values.add(jsonNodeToValue(v)));
            return values;
        }
        if (node.isBoolean()) {
            return JsonNodes.asBoolean(node, false);
        }
        if (node.isIntegralNumber()) {
            return JsonNodes.asLong(node, 0L);
        }
        if (node.isFloatingPointNumber()) {
            return JsonNodes.asDouble(node, 0.0);
        }
        return JsonNodes.asText(node);
    }
}
