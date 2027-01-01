package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Routes each CloudFormation resource to the per-service provisioner that owns its type, through
 * {@link CloudFormationResourceRegistry}, and holds the two behaviours no provisioner owns: a type
 * nothing serves is stubbed (or refused, in strict mode), and a delete nothing serves is reported.
 * It also answers the engine's update-lifecycle questions (cleanup, rollback, replacement tracking)
 * by delegating to the owner, and offers Cloud Control its stack-less entry points.
 *
 * <p>No type-specific code belongs here. A new type gets a per-service provisioner; this class
 * only dispatches.
 */
@ApplicationScoped
public class CfnResourceDispatcher {

    private static final Logger LOG = Logger.getLogger(CfnResourceDispatcher.class);
    /** The stack and logical id a resource created with no enclosing stack is provisioned, and named, under. */
    private static final String STANDALONE_STACK = "cloudcontrol";
    private static final String STANDALONE_RESOURCE = "resource";
    private static final int MAX_CLEANUP_ATTEMPTS = 3;

    /** The service segment of a stub's {@code Arn} attribute: the mark of a resource nothing was created for. */
    private static final String STUB_ARN_SERVICE = "stub";

    private final ObjectMapper objectMapper;
    private final CloudFormationResourceRegistry registry;
    private final CfnDynamicReferences dynamicReferences;
    private final EmulatorConfig config;

    @Inject
    public CfnResourceDispatcher(ObjectMapper objectMapper, CloudFormationResourceRegistry registry,
                                 CfnDynamicReferences dynamicReferences, EmulatorConfig config) {
        this.objectMapper = objectMapper;
        this.registry = registry;
        this.dynamicReferences = dynamicReferences;
        this.config = config;
    }

    /**
     * Whether the generic custom-resource handler serves a type, as the registry routes it; see
     * {@link CloudFormationResourceRegistry#isCustomResourceType}.
     */
    public boolean isCustomResourceType(String resourceType) {
        return registry.isCustomResourceType(resourceType);
    }

    /** Whether a provisioner serves {@code resourceType}, so a stack's resource of it is created and updated. */
    public boolean provisions(String resourceType) {
        return registry.forType(resourceType).isPresent();
    }

    public boolean createsInParallel(String resourceType) {
        return registry.forType(resourceType).map(owner -> owner.createsInParallel(resourceType)).orElse(false);
    }

    /** See {@link CfnResourceProvisioner#conditionallyReplacingProperties}; none for a type nothing serves. */
    public Set<String> conditionallyReplacingProperties(String resourceType) {
        return registry.forType(resourceType)
                .map(owner -> owner.conditionallyReplacingProperties(resourceType)).orElse(Set.of());
    }

    /** Resolve an attribute using its resource owner's declared type. */
    public JsonNode attributeValue(String resourceType, String attributeName, String value) {
        return registry.forType(resourceType)
                .map(owner -> owner.attributeValue(resourceType, attributeName, value))
                .orElseGet(() -> objectMapper.getNodeFactory().textNode(value));
    }

    /** The attributes of {@code resource} that another resource can change, as they are now; see the provisioner hook. */
    public Map<String, String> currentAttributes(StackResource resource, String region) {
        return registry.forType(resource.getResourceType())
                .map(owner -> owner.currentAttributes(resource, region))
                .orElse(Map.of());
    }

    /**
     * Provisions a single resource and returns the populated StackResource (physical id and
     * attributes set).
     *
     * <p>A resource type with no provisioner is stubbed: a synthetic physical id, an
     * {@code arn:<partition>:stub:::<LogicalId>} ARN attribute and {@code CREATE_COMPLETE}, logged at warn and
     * carrying a status reason saying nothing was created. With
     * {@code floci.services.cloudformation.allow-stub-unsupported-resource-types} off it comes back
     * {@code CREATE_FAILED} instead, with no physical id.
     *
     * <p>A resource whose properties set one that Floci accepts and does not apply, as
     * {@link CfnIgnoredProperties} lists them, is provisioned without it, logged at warn and carrying
     * a status reason that names it. With
     * {@code floci.services.cloudformation.allow-ignored-properties} off it comes back
     * {@code CREATE_FAILED} instead, before anything is provisioned.
     */
    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                null, Map.of());
    }

    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                existingPhysicalId, existingAttributes, event -> {}, null);
    }

    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes, Consumer<StackEvent> progress,
                                   JsonNode priorProperties) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                existingPhysicalId, existingAttributes, progress, priorProperties, null);
    }

    /**
     * {@code priorProperties} are the resource's properties in the previous template, unresolved,
     * or null when there is none; see {@link ProvisionContext#previouslyDeclared(String)}.
     * {@code changes} is what the engine found changed in them, or null when it made no statement;
     * see {@link ProvisionContext#changes(String, JsonNode)}.
     */
    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes, Consumer<StackEvent> progress,
                                   JsonNode priorProperties, PropertyChanges changes) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                existingPhysicalId, existingAttributes, progress, priorProperties, changes, null, null, null);
    }

    /**
     * The same with the permissions boundary a delegation registered for whoever created the stack,
     * which the role provisioner applies to a role it creates, {@code priorEngine}, which
     * resolves {@code priorProperties} with the previous deployment's parameters, and the IAM user or
     * role CloudFormation acts for; see {@link ProvisionContext}.
     */
    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes, Consumer<StackEvent> progress,
                                   JsonNode priorProperties, PropertyChanges changes,
                                   String delegatedRoleBoundaryArn, CloudFormationTemplateEngine priorEngine,
                                   String callerPrincipalArn) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                existingPhysicalId, existingAttributes, progress, priorProperties, changes,
                delegatedRoleBoundaryArn, priorEngine, callerPrincipalArn, null);
    }

    /** The same, telling {@code generatedNames} each name the provisioner generates; see {@link ProvisionContext}. */
    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes, Consumer<StackEvent> progress,
                                   JsonNode priorProperties, PropertyChanges changes,
                                   String delegatedRoleBoundaryArn, CloudFormationTemplateEngine priorEngine,
                                   String callerPrincipalArn, BiConsumer<String, String> generatedNames) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                existingPhysicalId, existingAttributes, progress, priorProperties, changes,
                delegatedRoleBoundaryArn, priorEngine, callerPrincipalArn, true, generatedNames);
    }

    public StackResource provisionPreviousProperties(StackResource previous, JsonNode properties, CloudFormationTemplateEngine engine,
            String region, String accountId, String stackName, Consumer<StackEvent> progress, JsonNode priorProperties,
            PropertyChanges changes, String delegatedRoleBoundaryArn, CloudFormationTemplateEngine priorEngine,
            String callerPrincipalArn) {
        return provision(previous.getLogicalId(), previous.getResourceType(), properties, engine, region, accountId,
                stackName, previous.getPhysicalId(), previous.getAttributes(), progress, priorProperties, changes,
                delegatedRoleBoundaryArn, priorEngine, callerPrincipalArn, false, null);
    }

    /**
     * {@code inStack} is false for Cloud Control's requests, which have no stack events to
     * name an ignored property in, so the properties Floci does not apply are neither named nor refused.
     */
    private StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                    CloudFormationTemplateEngine engine, String region, String accountId,
                                    String stackName, String existingPhysicalId,
                                    Map<String, String> existingAttributes, Consumer<StackEvent> progress,
                                    JsonNode priorProperties, PropertyChanges changes,
                                    String delegatedRoleBoundaryArn, CloudFormationTemplateEngine priorEngine,
                                    String callerPrincipalArn, boolean inStack,
                                    BiConsumer<String, String> generatedNames) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setResourceType(resourceType);
        resource.setPhysicalId(existingPhysicalId);
        if (existingAttributes == null) {
            existingAttributes = Map.of();
        }
        resource.setAttributes(new HashMap<>(existingAttributes));

        try {
            CfnResourceProvisioner owner = registry.forType(resourceType).orElse(null);
            if (owner != null) {
                List<String> ignored = inStack ? CfnIgnoredProperties.setIn(resourceType, properties) : List.of();
                if (!ignored.isEmpty() && !ignoredPropertiesAllowed()) {
                    // Before the provisioner runs, so nothing is created for a resource the stack
                    // then rolls back.
                    throw new AwsException("ValidationError", ignoredPropertiesMessage(resourceType, ignored), 400);
                }
                ProvisionContext ctx = new ProvisionContext(engine, region, accountId, stackName, existingPhysicalId,
                        progress, priorProperties, changes, delegatedRoleBoundaryArn, priorEngine, callerPrincipalArn,
                        generatedNames);
                // Read on every provision, before the provisioner runs, so a missing or malformed table
                // fails ahead of any side effect, on a create as on an update.
                boolean engineRecords = CfnReplacementPolicy.engineRecords(resourceType) && ctx.isUpdate();
                owner.provision(resource, properties, ctx);
                // A provisioner that migrated a stub without writing its own Arn would leave the
                // stub's, and the real resource would read as a stub on its next update.
                String arn = resource.getAttributes().get("Arn");
                if (stubLogicalId(arn) != null) {
                    resource.getAttributes().remove("Arn");
                }
                // The service is back on, so the real resource has every attribute it declares.
                resource.getAttributes().remove(CloudFormationTemplateEngine.SERVICE_DISABLED_ATTR);
                // An engine row of replacement-policy.tsv: the dispatcher records the replacement, with the
                // attributes from before the update. A type moves to engine only when its provisioner
                // changed nothing but __Floci keys before its own snapshot; ReplacementCleanup restores
                // none of those except __FlociUses* and *TagKeys.
                if (engineRecords) {
                    ReplacementCleanup.record(resource, ctx, existingAttributes);
                }
                if (!ignored.isEmpty()) {
                    // Warn and give a status reason, as for a stub: the resource reports success while
                    // the properties named here had no effect.
                    LOG.warnv("Resource {0} ({1}) sets properties Floci does not apply: {2}. Set "
                                    + "floci.services.cloudformation.allow-ignored-properties=false to fail "
                                    + "the resource instead.",
                            logicalId, resourceType, String.join(", ", ignored));
                    String reason = ignoredPropertiesMessage(resourceType, ignored)
                            + (ignored.size() == 1 ? " It was accepted and has no effect."
                                    : " They were accepted and have no effect.");
                    resource.setStatusReason(resource.getStatusReason() == null ? reason
                            : resource.getStatusReason() + " " + reason);
                }
            } else if (registry.isServiceDisabled(resourceType) && existingPhysicalId != null
                    && !isStub(existingPhysicalId, resource.getAttributes())) {
                // A real resource a stack created while the service was on. Stubbing it would
                // replace its physical id and the stack would lose the entity, so refuse instead.
                throw new AwsException("ValidationError", "The service for " + resourceType
                        + " is disabled, so the existing resource " + existingPhysicalId
                        + " cannot be updated.", 400);
            } else if (!stubUnsupportedResourceTypesAllowed()) {
                // Before the physical id below is assigned, so the Cloud Control path sees a
                // resource with none and reports this message rather than a success. On the stack
                // path the catch below turns it into CREATE_FAILED with the same sentence, which
                // rolls the stack back.
                throw new AwsException("ValidationError", unavailableResourceTypeMessage(resourceType), 400);
            } else {
                // Warn, not debug, and a status reason on the resource: the stub reports
                // CREATE_COMPLETE while creating nothing, so without both the stack is
                // indistinguishable from one where every resource was really provisioned. The
                // reason reaches DescribeStackEvents through the event CloudFormationService
                // already builds from it.
                if (registry.isServiceDisabled(resourceType)) {
                    LOG.warnv("Stubbing resource type {0} ({1}): its service is disabled, so nothing "
                                    + "is created for it. {2}",
                            resourceType, logicalId, enableServiceHint(resourceType));
                } else {
                    LOG.warnv("Stubbing unsupported resource type {0} ({1}): nothing is created "
                                    + "for it. Set floci.services.cloudformation."
                                    + "allow-stub-unsupported-resource-types=false to fail the "
                                    + "stack instead.",
                            resourceType, logicalId);
                }
                resource.setStatusReason(unavailableResourceTypeMessage(resourceType)
                        + " It was stubbed and nothing was created for it.");
                resource.setPhysicalId(logicalId + "-" + UUID.randomUUID().toString().substring(0, 8));
                resource.getAttributes().put("Arn", stubArn(region, logicalId));
                if (registry.isServiceDisabled(resourceType)) {
                    resource.getAttributes().put(CloudFormationTemplateEngine.SERVICE_DISABLED_ATTR, "true");
                }
            }
            resource.setStatus("CREATE_COMPLETE");
        } catch (Exception e) {
            LOG.warnv("Failed to provision {0} ({1}): {2}", resourceType, logicalId, e.getMessage());
            resource.setStatus("CREATE_FAILED");
            resource.setStatusReason(e.getMessage());
        }
        return resource;
    }

    /**
     * The {@code Arn} attribute of the stub for {@code logicalId} in a stack of {@code region}, in that
     * Region's partition: {@code arn:<partition>:stub:::<LogicalId>}.
     */
    static String stubArn(String region, String logicalId) {
        return AwsArnUtils.Arn.global(AwsRegions.partitionFor(region), STUB_ARN_SERVICE, "", logicalId).toString();
    }

    /**
     * The logical id a stub {@code Arn} attribute names, or null when {@code arn} is not a stub's. The
     * partition is not compared: a stack an older Floci stubbed carries {@code aws} whatever its Region.
     */
    static String stubLogicalId(String arn) {
        if (!AwsArnUtils.isArn(arn)) {
            return null;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        boolean stub = STUB_ARN_SERVICE.equals(parsed.service()) && parsed.region().isEmpty()
                && parsed.accountId().isEmpty() && !parsed.resource().isEmpty();
        return stub ? parsed.resource() : null;
    }

    /**
     * Whether this resource is a dispatcher stub, which names nothing that exists: a stub {@code Arn},
     * the stub's own {@code <LogicalId>-<8 hex>} id and internal {@code __Floci} attributes only.
     * A real resource an older Floci migrated without dropping the stub's {@code Arn} fails the id
     * or attribute check, so it does not read as one.
     */
    static boolean isStub(String physicalId, Map<String, String> attributes) {
        String logicalId = stubLogicalId(attributes.get("Arn"));
        if (logicalId == null) {
            return false;
        }
        if (physicalId == null || !physicalId.matches(Pattern.quote(logicalId) + "-[0-9a-f]{8}")) {
            return false;
        }
        for (String key : attributes.keySet()) {
            if (!"Arn".equals(key) && !key.startsWith("__Floci")) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether a resource type with no provisioner may be stubbed. The dispatchers hand-built in
     * unit tests carry no config; absent configuration means the documented default, which here is
     * the lenient behaviour, so the test reads {@code config == null ||}.
     */
    private boolean stubUnsupportedResourceTypesAllowed() {
        return config == null || config.services().cloudformation().allowStubUnsupportedResourceTypes();
    }

    /**
     * Whether a resource may be provisioned while it sets a property Floci accepts and does not apply.
     * Absent configuration means the documented default, as for {@link #stubUnsupportedResourceTypesAllowed}.
     */
    private boolean ignoredPropertiesAllowed() {
        return config == null || config.services().cloudformation().allowIgnoredProperties();
    }

    /** What Floci says about the properties of a resource it accepts and does not apply. */
    private static String ignoredPropertiesMessage(String resourceType, List<String> ignored) {
        return "Floci does not apply " + (ignored.size() == 1 ? "this property" : "these properties") + " of "
                + resourceType + ": " + String.join(", ", ignored) + ".";
    }

    /** What Floci says about a resource type it will not provision: unsupported, or its service is off. */
    private String unavailableResourceTypeMessage(String resourceType) {
        if (!registry.isServiceDisabled(resourceType)) {
            return unsupportedResourceTypeMessage(resourceType);
        }
        return "Resource type " + resourceType + " is not provisioned because its Floci service is disabled. "
                + enableServiceHint(resourceType);
    }

    private String enableServiceHint(String resourceType) {
        String flag = registry.serviceEnabledFlag(resourceType);
        return flag == null ? "Enable the service to provision it."
                : "Set " + flag + "=true to provision it.";
    }

    /** The one sentence Floci says about a resource type it has no provisioner for. */
    private static String unsupportedResourceTypeMessage(String resourceType) {
        return "Resource type " + resourceType + " is not supported by Floci.";
    }

    /**
     * Provisions a single resource with no enclosing CloudFormation stack, the Cloud Control
     * {@code CreateResource} path. Cloud Control DesiredState carries resolved values (no
     * intrinsics), so a minimal template engine suffices; any type a stack can create, Cloud
     * Control can too.
     */
    public StackResource provisionStandalone(String resourceType, JsonNode properties, String region,
                                             String accountId) {
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone(accountId, region,
                STANDALONE_STACK, objectMapper,
                value -> dynamicReferences.resolveDynamicReferences(value, region, false));
        StackResource resource = provision(STANDALONE_RESOURCE, resourceType, properties, engine, region, accountId,
                STANDALONE_STACK, null, Map.of(), event -> {}, null, null, null, null, null, false, null);
        // No stack wraps a Cloud Control create, so it commits here; its attributes are kept for the
        // DeleteResource that follows, which must delete rather than undo the create.
        if (resource != null && !"CREATE_FAILED".equals(resource.getStatus())) {
            CfnRollback.commitCreate(resource);
        }
        return resource;
    }

    /**
     * Updates in place a resource {@link #provisionStandalone} created, the Cloud Control {@code UpdateResource} path,
     * from {@code priorProperties} to {@code properties}. The caller refuses a change that would need a new resource.
     *
     * <p>A failed update comes back {@code CREATE_FAILED} with the physical id it had and with the attributes to keep:
     * those it had, and what the attempt left for a later update or delete to clean up. As in AWS, what the attempt had
     * already changed stays changed, unless the provisioner undoes it.
     */
    public StackResource updateStandalone(String resourceType, JsonNode properties, JsonNode priorProperties,
                                          String region, String accountId, String physicalId,
                                          Map<String, String> attributes) {
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone(accountId, region,
                STANDALONE_STACK, objectMapper,
                value -> dynamicReferences.resolveDynamicReferences(value, region, false));
        StackResource updated = provision(STANDALONE_RESOURCE, resourceType, properties, engine, region, accountId,
                STANDALONE_STACK, physicalId, attributes, event -> {}, priorProperties,
                PropertyChanges.between(resourceType, true, priorProperties, properties, null, null, false),
                null, null, null, false, null);
        if ("CREATE_FAILED".equals(updated.getStatus())) {
            return failedStandaloneUpdate(updated, physicalId, attributes);
        }
        UpdateCleanupResult cleanup = completeUpdate(updated);
        while (cleanup.applicable() && !cleanup.complete() && cleanup.attempts() < MAX_CLEANUP_ATTEMPTS) {
            cleanup = completeUpdate(updated);
        }
        if (cleanup.applicable() && !cleanup.complete()) {
            LOG.warnv("Could not delete {0} {1}, which an update displaced: {2}", resourceType,
                    cleanup.previousPhysicalId(), cleanup.failureReason());
        }
        clearUpdate(updated);
        CfnRollback.commitCreate(updated);
        return updated;
    }

    private StackResource failedStandaloneUpdate(StackResource attempted, String physicalId,
                                                 Map<String, String> attributes) {
        if (retainsFailedUpdateState(attempted)) {
            try {
                rollbackUpdate(attempted);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not undo the failed update of {0} {1}", attempted.getResourceType(), physicalId);
            }
            return attempted;
        }
        StackResource kept = new StackResource();
        kept.setLogicalId(attempted.getLogicalId());
        kept.setResourceType(attempted.getResourceType());
        kept.setPhysicalId(physicalId);
        kept.setAttributes(new HashMap<>(attributes));
        mergeFailedUpdateResourceTracking(kept, attempted);
        kept.setStatus(attempted.getStatus());
        kept.setStatusReason(attempted.getStatusReason());
        return kept;
    }

    /** A name of the form {@link #provisionStandalone} generates for a resource whose properties give it none. */
    public String generateStandaloneName(String resourceType, JsonNode properties) {
        String generated = ProvisionContext.generatePhysicalName(STANDALONE_STACK, STANDALONE_RESOURCE, 0, false);
        return registry.forType(resourceType)
                .map(owner -> owner.generatedName(resourceType, properties, generated)).orElse(generated);
    }

    /**
     * The name a {@code resourceType} resource with {@code properties} gets from {@code generated}, a name
     * {@link ProvisionContext#generatePhysicalName} generated for it, as a FIFO queue's ends in {@code .fifo}.
     */
    public String generatedName(String resourceType, JsonNode properties, String generated) {
        return registry.forType(resourceType)
                .map(owner -> owner.generatedName(resourceType, properties, generated)).orElse(generated);
    }

    /**
     * Deletes a resource by type and physical id with no enclosing stack, the Cloud Control
     * {@code DeleteResource} path, with the attributes recorded when the resource was created:
     * custom resources, EKS nodegroups and IAM inline policies cannot be deleted from type and
     * physical id alone, so without these their delete silently no-ops.
     */
    public void deleteStandalone(String resourceType, String identifier, String region,
                                 Map<String, String> attributes) {
        StackResource resource = new StackResource();
        resource.setResourceType(resourceType);
        resource.setPhysicalId(identifier);
        resource.setAttributes(new HashMap<>(attributes == null ? Map.of() : attributes));
        delete(resource, region);
    }

    /**
     * Deletes a provisioned resource. The owning provisioner gets the whole resource, so an
     * attribute-aware delete can read its create-time attributes, and an exact type match always
     * beats the {@code Custom::} fallback the registry applies.
     */
    public void delete(StackResource resource, String region) {
        String resourceType = resource.getResourceType();
        CfnResourceProvisioner owner = registry.forType(resourceType).orElse(null);
        if (owner != null) {
            owner.delete(resource, region);
            return;
        }
        if (registry.isServiceDisabled(resourceType)
                && !isStub(resource.getPhysicalId(), resource.getAttributes())) {
            // Completing this delete would drop the stack's record of an entity still there.
            throw new AwsException("ValidationError", "The service for " + resourceType
                    + " is disabled, so " + resource.getPhysicalId() + " cannot be deleted.", 400);
        }
        delete(resourceType, resource.getPhysicalId(), region);
    }

    /** Whether another of {@code stackResources} still declares what {@code resource} made, so its delete keeps it. */
    public boolean isDeclaredElsewhere(StackResource resource, String region, Collection<StackResource> stackResources) {
        return registry.forType(resource.getResourceType())
                .map(owner -> owner.isDeclaredElsewhere(resource, region, stackResources))
                .orElse(false);
    }

    /**
     * Deletes a single resource by type and physical id. Failures propagate to the caller so the
     * stack transitions to DELETE_FAILED, matching AWS: deleting a non-empty S3 bucket raises
     * BucketNotEmpty and must not be reported as a successful stack deletion.
     */
    public void delete(String resourceType, String physicalId, String region) {
        CfnResourceProvisioner owner = registry.forType(resourceType).orElse(null);
        if (owner != null) {
            owner.delete(resourceType, physicalId, region);
            return;
        }
        // Warn for the same reason the create path does: the delete reports success over a type
        // nothing here removes, and at debug that is invisible at the default log level. The line
        // names the physical id without claiming a resource survives it: a stubbed type left
        // nothing behind.
        LOG.warnv("No delete implemented for resource type {0}: {1} is not removed here.",
                resourceType, physicalId);
    }

    /**
     * One attempt at deleting what this update's replacement displaced, delegated to the
     * provisioner that owns the type.
     */
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return registry.forType(resource.getResourceType())
                .map(owner -> owner.completeUpdate(resource))
                .filter(UpdateCleanupResult::applicable)
                .orElseGet(UpdateCleanupResult::notApplicable);
    }

    /** Cleanup owed by an unfinished update while deleting the enclosing stack. */
    public UpdateCleanupResult completeDeleteCleanup(StackResource resource) {
        return registry.forType(resource.getResourceType())
                .map(owner -> owner.completeDeleteCleanup(resource))
                .filter(UpdateCleanupResult::applicable)
                .orElseGet(UpdateCleanupResult::notApplicable);
    }

    /** Clears completed replacement cleanup without assuming a stack update committed. */
    public void clearDeleteCleanup(StackResource resource) {
        registry.forType(resource.getResourceType()).ifPresent(owner -> owner.clearDeleteCleanup(resource));
    }

    /**
     * The physical id this update displaced, announced as DELETE_IN_PROGRESS before the stack
     * update closes. Each provisioner decides about {@code UpdateReplacePolicy: Retain} itself:
     * Retain keeps the entity a committed replacement displaced, not the replacement a failed
     * update created.
     */
    public String updateCleanupPhysicalId(StackResource resource) {
        return registry.forType(resource.getResourceType())
                .map(owner -> owner.updateCleanupPhysicalId(resource))
                .orElse(null);
    }

    /** Only an opted-in provisioner may keep a failed update attempt in place of the previous resource. */
    public boolean retainsFailedUpdateState(StackResource resource) {
        return registry.forType(resource.getResourceType())
                .map(owner -> owner.retainsFailedUpdateState(resource))
                .orElse(false);
    }

    public boolean requiresUpdateRecovery(StackResource resource) {
        return registry.forType(resource.getResourceType())
                .map(owner -> owner.requiresUpdateRecovery(resource))
                .orElse(false);
    }

    /** Whether this update replaced the resource's physical entity, so the stack has cleanup pending. */
    public boolean hasReplacementUpdate(StackResource resource) {
        return registry.forType(resource.getResourceType())
                .map(owner -> owner.hasReplacementUpdate(resource))
                .orElse(false);
    }

    /** Whether the owner of a type says it takes its parent's physical id; see the provisioner hook. */
    public boolean takesParentPhysicalId(String resourceType) {
        return registry.forType(resourceType)
                .map(owner -> owner.takesParentPhysicalId(resourceType))
                .orElse(false);
    }

    /** Whether the owner of a type says a prefix of its id can name its parent; see the provisioner hook. */
    public boolean idPrefixCanNameParent(String resourceType) {
        return registry.forType(resourceType)
                .map(owner -> owner.idPrefixCanNameParent(resourceType))
                .orElse(true);
    }

    /** Drops the cleanup bookkeeping this update left on the resource. */
    public void clearUpdate(StackResource resource) {
        registry.forType(resource.getResourceType())
                .ifPresent(owner -> owner.clearUpdate(resource));
    }

    /**
     * Puts the physical entity back to its pre-update configuration when a later resource fails
     * the stack update, delegated to the provisioner that owns the type.
     */
    public boolean rollbackUpdate(StackResource resource) {
        return rollbackUpdate(resource, event -> {});
    }

    public boolean rollbackUpdate(StackResource resource, Consumer<StackEvent> progress) {
        return registry.forType(resource.getResourceType())
                .map(owner -> owner.rollbackUpdate(resource, progress))
                .orElse(false);
    }

    public boolean rollsBackByPreviousProperties(StackResource previous) {
        return !isStub(previous.getPhysicalId(), previous.getAttributes())
                && registry.forType(previous.getResourceType()).isPresent()
                && CfnRollbackPolicy.replays(previous.getResourceType());
    }

    /**
     * Carries ownership discovered by a failed update, and the snapshot of an undo it could not
     * complete, onto the last known-good resource metadata that CloudFormation restores. Only
     * additive tracking belongs here; normal attempted attributes must not overwrite the committed
     * resource state.
     */
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        // Any provisioner using ReplacementCleanup: an entity the failed attempt created and could
        // not remove is owed to the next cleanup, which runs on the restored resource.
        ReplacementCleanup.mergeDisplaced(previous, attempted);
        if (!Objects.equals(previous.getResourceType(), attempted.getResourceType())) {
            return;
        }
        // Provisioners that track their own generated sub-resources (ApiGatewayV2's Api body
        // routes, integrations and authorizers) carry that tracking forward themselves.
        registry.forType(previous.getResourceType())
                .ifPresent(owner -> owner.mergeFailedUpdateResourceTracking(previous, attempted));
    }
}
