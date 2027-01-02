package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.StringNode;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Provisions and deletes the CloudFormation resource types for a single service. Implementations
 * inject only
 * the service they wrap and are discovered via CDI by {@link CloudFormationResourceRegistry}.
 *
 * <p>{@code provision} mutates the passed {@link StackResource} in place — setting its physical
 * id and populating its attributes for {@code Fn::GetAtt} — exactly as the original per-type
 * methods did. {@code resource.getResourceType()} disambiguates when a provisioner serves more
 * than one type.
 */
public interface CfnResourceProvisioner {

    Set<String> resourceTypes();

    /** Opt in only when creation may overlap other independent resources in the same stack. */
    default boolean createsInParallel(String resourceType) {
        return false;
    }

    /** GetAtt attributes the registry schema types as integers, by resource type. */
    default Map<String, Set<String>> integerAttributes() {
        return Map.of();
    }

    /** GetAtt attributes the registry schema types as objects or arrays, stored as JSON text, by resource type. */
    default Map<String, Set<String>> jsonAttributes() {
        return Map.of();
    }

    /**
     * GetAtt attributes the registry schema types as arrays of strings, stored as comma-separated text, by resource
     * type. An empty text is an empty list.
     */
    default Map<String, Set<String>> commaListAttributes() {
        return Map.of();
    }

    /** The JSON type of a stored GetAtt value; most resource attributes are strings. */
    default JsonNode attributeValue(String resourceType, String attributeName, String value) {
        if (integerAttributes().getOrDefault(resourceType, Set.of()).contains(attributeName)) {
            return LongNode.valueOf(Long.parseLong(value));
        }
        if (jsonAttributes().getOrDefault(resourceType, Set.of()).contains(attributeName)) {
            try {
                return StoredJson.MAPPER.readTree(value);
            } catch (JacksonException e) {
                throw new IllegalStateException("Invalid stored " + resourceType + " attribute " + attributeName, e);
            }
        }
        if (commaListAttributes().getOrDefault(resourceType, Set.of()).contains(attributeName)) {
            return StoredJson.MAPPER.valueToTree(value.isEmpty() ? List.of() : List.of(value.split(",")));
        }
        return StringNode.valueOf(value);
    }

    /**
     * The name a resource of {@code properties} that give it none is created under, made of {@code generated}, the one
     * the stack generates for it.
     */
    default String generatedName(String resourceType, JsonNode properties, String generated) {
        return generated;
    }

    /**
     * The top-level properties outside the create-only table whose change replaces the resource or not
     * depending on what changed in them, which {@link #provision} decides. A change set reports such a
     * change as {@code Replacement: Conditional}.
     */
    default Set<String> conditionallyReplacingProperties(String resourceType) {
        return Set.of();
    }

    void provision(StackResource resource, JsonNode properties, ProvisionContext ctx);

    /**
     * The {@code Fn::GetAtt} attributes of a provisioned resource that another resource can change, as they are now:
     * a VPC's blocks, which a {@code VPCCidrBlock} adds to. The stack records them after each resource it
     * provisions, and an update then also updates the resources that read one that moved. Empty when the entity is gone, which keeps the recorded ones.
     */
    default Map<String, String> currentAttributes(StackResource resource, String region) {
        return Map.of();
    }

    /**
     * True when the service this provisioner wraps is turned off. {@link CloudFormationResourceRegistry}
     * then serves none of its types, so the dispatcher stubs them instead of provisioning them.
     */
    default boolean serviceDisabled() {
        return false;
    }

    /** The config property that turns this provisioner's service on, named in messages about it being off. */
    default String serviceEnabledFlag() {
        return null;
    }

    /** Most implementations delegate to {@code service.deleteX(physicalId, region)}. */
    default void delete(String resourceType, String physicalId, String region) {
        // no-op by default: some resource types have no backing delete
    }

    /**
     * Delete with the resource's create-time attributes in hand. Override this when the physical id
     * alone cannot identify what to delete — a lifecycle hook name is unique only within its Auto
     * Scaling group, for instance. The default drops to the id-only form above.
     */
    default void delete(StackResource resource, String region) {
        delete(resource.getResourceType(), resource.getPhysicalId(), region);
    }

    /**
     * Whether another of {@code stackResources}, the stack's resources as they are now, still
     * declares what this one made. The stack then drops the resource without deleting anything.
     */
    default boolean isDeclaredElsewhere(StackResource resource, String region,
                                        Collection<StackResource> stackResources) {
        return false;
    }

    /**
     * Restores the resource after a failed stack update, and returns whether it did.
     * The default rolls back a recorded replacement. {@code CloudFormationService} reports
     * "Rollback is not implemented" on false unless the type has a {@code replay} row in {@link CfnRollbackPolicy}.
     */
    default boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete);
    }

    default boolean rollbackUpdate(StackResource resource, Consumer<StackEvent> progress) {
        return rollbackUpdate(resource);
    }

    /**
     * True when this provisioner keeps the failed update attempt's own identity and tracking for
     * its {@code rollbackUpdate}, so the engine must not restore the previous resource over it.
     */
    default boolean retainsFailedUpdateState(StackResource resource) {
        return false;
    }

    /** Whether a prior failed rollback must be retried before even an outputs-only update commits. */
    default boolean requiresUpdateRecovery(StackResource resource) {
        return false;
    }

    /**
     * The physical id of the entity selected for replacement cleanup, or null when none is owed.
     * {@code CloudFormationService} announces it as DELETE_IN_PROGRESS
     * before the stack update is closed, and names it in the status reason when the delete fails.
     * The default selects from recorded replacements, honoring {@code UpdateReplacePolicy: Retain}
     * for displaced entities.
     */
    default String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    /**
     * Runs one attempt at deleting the displaced entity, after the stack update has committed.
     * Called again for each retry, so the attempt count and the last failure live on the resource
     * rather than in the caller. The default processes recorded replacements using {@link #delete(String, String, String)}.
     */
    default UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    /**
     * Deletes entities displaced by an unfinished update before the stack itself is deleted.
     * The default uses normal replacement cleanup. A provisioner may distinguish this operation
     * from committing an update when it still carries configuration needed for rollback.
     */
    default UpdateCleanupResult completeDeleteCleanup(StackResource resource) {
        return completeUpdate(resource);
    }

    /**
     * Whether this update replaced the physical entity, so the stack has cleanup pending and enters
     * UPDATE_COMPLETE_CLEANUP_IN_PROGRESS. The default checks for recorded displaced entities.
     */
    default boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    /**
     * Whether a resource of {@code resourceType} takes the physical id of the resource it depends
     * on as its own, as a bucket policy takes its bucket's name. The stack then deletes one left
     * behind before whatever else holds that id. The default is no.
     */
    default boolean takesParentPhysicalId(String resourceType) {
        return false;
    }

    /**
     * Whether a prefix of a {@code resourceType} physical id, up to a {@code /}, {@code :} or
     * {@code |}, can be the physical id of the resource it belongs to, as {@code function|sid} is
     * a Lambda permission's. The stack then deletes one left behind before that resource. The
     * default is yes; a type whose id only joins parts of its own identity says no.
     */
    default boolean idPrefixCanNameParent(String resourceType) {
        return true;
    }

    /**
     * Drops the bookkeeping the replacement cleanup kept on the resource, once the displaced entity
     * is gone or its deletion is given up on. The default preserves entries with attempts left.
     */
    default void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    /**
     * Drops completed replacement cleanup during stack deletion. The default preserves the normal
     * cleanup behavior; an override may keep rollback configuration until the managed entity is
     * successfully deleted.
     */
    default void clearDeleteCleanup(StackResource resource) {
        clearUpdate(resource);
    }

    /**
     * Carries additive tracking a failed update discovered onto the last known-good resource
     * metadata CloudFormation restores: entities the failed attempt created but could not remove,
     * so they are not orphaned, and the snapshot of an undo the attempt could not complete, so a
     * ContinueUpdateRollback can try it again, or report again that it cannot. Only additive
     * tracking belongs here; committed resource state must not be overwritten. The default has
     * none to carry.
     */
    default void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        // no-op by default: only a provisioner with tracking of its own to carry (generated
        // sub-resources, cleanup entries, an undo snapshot) needs this
    }

    /** Keeps the mapper private, which an interface field cannot be. */
    final class StoredJson {
        private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

        private StoredJson() {
        }
    }
}
