package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.AliasTarget;
import io.floci.aws.services.route53.model.ChangeInfo;
import io.floci.aws.services.route53.model.CidrRoutingConfig;
import io.floci.aws.services.route53.model.HealthCheck;
import io.floci.aws.services.route53.model.HealthCheckConfig;
import io.floci.aws.services.route53.model.HostedZone;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.aws.services.route53.model.VpcAssociation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Provisions {@code AWS::Route53::HostedZone}, {@code AWS::Route53::RecordSet},
 * {@code AWS::Route53::RecordSetGroup} and {@code AWS::Route53::HealthCheck}.
 *
 * <p>A record set is written into its hosted zone through {@code ChangeResourceRecordSets}. On stack
 * create, and on an update that changes the record's identity (zone, Name, Type or SetIdentifier), the
 * record is sent as a CREATE, so a record another owner already holds at that identity fails the
 * stack. An update that keeps the identity is sent as an UPSERT, which replaces whatever record holds
 * that identity. {@code Ref} is the record name, and stack delete removes the record with a matching
 * DELETE change. The schema-required {@code Type} and {@code Name} are validated, and the zone is
 * taken from {@code HostedZoneId} (or resolved from {@code HostedZoneName}), since a record cannot be
 * written without one. No {@code Fn::GetAtt} attribute is published: the registry lists {@code Id} as
 * read-only, but the type has no registry handlers and the resource specification gives it no
 * attributes, so {@code Ref} is its only reference.
 *
 * <p>A record set group writes all its record sets in one change batch; see
 * {@link #provisionRecordSetGroup}.
 */
@ApplicationScoped
public class Route53CfnProvisioner implements CfnResourceProvisioner {
    static final String HOSTED_ZONE = "AWS::Route53::HostedZone";
    static final String RECORD_SET = "AWS::Route53::RecordSet";
    static final String RECORD_SET_GROUP = "AWS::Route53::RecordSetGroup";
    static final String HEALTH_CHECK = "AWS::Route53::HealthCheck";

    /** The registry schema's create-only HealthCheckConfig members. */
    private static final List<String> HEALTH_CHECK_CREATE_ONLY = List.of("Type", "RequestInterval", "MeasureLatency");
    /** The registry schema's HealthCheckConfig.Type enum. */
    private static final List<String> HEALTH_CHECK_TYPES = List.of("CALCULATED", "CLOUDWATCH_METRIC", "HTTP",
            "HTTP_STR_MATCH", "HTTPS", "HTTPS_STR_MATCH", "TCP", "RECOVERY_CONTROL");
    // Describes the check as its public attributes do, so a replacement rollback puts it back.
    private static final String HEALTH_CHECK_CREATE_ONLY_ATTR = CfnRollback.USES_ATTR_PREFIX + "Route53HealthCheckCreateOnly";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    // Create-time values a record's delete needs to build a matching DELETE change; kept off the
    // published attributes by the __Floci prefix, as the other provisioners do.
    private static final String RECORD_ZONE_ATTR = "__FlociRoute53RecordZoneId";
    private static final String RECORD_TYPE_ATTR = "__FlociRoute53RecordType";
    private static final String RECORD_SET_ID_ATTR = "__FlociRoute53RecordSetIdentifier";
    // A group's records as it wrote them, which its DELETE changes must name exactly; its physical id
    // and attributes before an update, kept until the update commits or rolls back; the records a
    // failed update wrote that its rollback could not delete; and the cleanup's delete attempts.
    private static final String GROUP_RECORDS_ATTR = "__FlociRoute53GroupRecords";
    private static final String RECORD_UPDATE_ATTR = CfnRollback.ROUTE53_RECORD_UPDATE_SNAPSHOT_ATTR;
    private static final String GROUP_UPDATE_ATTR = "__FlociRoute53GroupUpdate";
    private static final String GROUP_OWED_ATTR = "__FlociRoute53GroupOwedDeletes";
    private static final String GROUP_CLEANUP_ATTEMPTS_ATTR = "__FlociRoute53GroupCleanupAttempts";
    private static final TypeReference<List<ResourceRecordSet>> RECORDS = new TypeReference<>() { };
    private static final TypeReference<Map<String, String>> ATTRIBUTES = new TypeReference<>() { };

    private static final Logger LOG = Logger.getLogger(Route53CfnProvisioner.class);

    private final Route53Service route53Service;

    @Inject
    public Route53CfnProvisioner(Route53Service route53Service) {
        this.route53Service = route53Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(HOSTED_ZONE, RECORD_SET, RECORD_SET_GROUP, HEALTH_CHECK);
    }

    @Override
    public JsonNode attributeValue(String resourceType, String attributeName, String value) {
        if (HOSTED_ZONE.equals(resourceType) && "NameServers".equals(attributeName)) {
            // Stack state stores assigned DNS names as comma-separated text.
            List<String> nameServers = value.isEmpty() ? List.of() : List.of(value.split(","));
            return MAPPER.valueToTree(nameServers);
        }
        return CfnResourceProvisioner.super.attributeValue(resourceType, attributeName, value);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        switch (resource.getResourceType()) {
            case "AWS::Route53::HostedZone" -> provisionHostedZone(resource, props, ctx);
            case "AWS::Route53::RecordSet" -> provisionRecordSet(resource, props, ctx);
            case "AWS::Route53::RecordSetGroup" -> provisionRecordSetGroup(resource, props, ctx);
            case "AWS::Route53::HealthCheck" -> provisionHealthCheck(resource, props, ctx);
            default -> throw new IllegalStateException(
                    "Route53CfnProvisioner received an unsupported type: " + resource.getResourceType());
        }
    }

    private void provisionRecordSet(StackResource resource, JsonNode props, ProvisionContext ctx) {
        // A snapshot an earlier update left is stale: that update committed or its rollback was skipped.
        resource.getAttributes().remove(RECORD_UPDATE_ATTR);
        Map<String, String> priorAttributes = new HashMap<>(resource.getAttributes());
        ResourceRecordSet rrs = recordSet(RECORD_SET, props, ctx);
        String name = ctx.resolveOptional(props, "Name");
        String type = rrs.getType();
        String setIdentifier = rrs.getSetIdentifier();
        String zoneId = resolveZoneId(RECORD_SET, props, ctx);

        // The record's identity is Name + Type + SetIdentifier within a zone. Re-applying the identity
        // this resource wrote last time is an UPSERT, which replaces whatever record holds that
        // identity. Any other identity, on stack create or on an update that changes it, is a record
        // the stack does not own yet, so it is a CREATE: a record another owner already holds under
        // that identity fails the stack instead of being taken over.
        boolean sameIdentity = isPriorIdentity(ctx, priorAttributes, zoneId, name, type, setIdentifier);
        String snapshot = ctx.isUpdate()
                ? recordSnapshotOf(ctx, priorAttributes, zoneId, name, type, setIdentifier) : null;
        route53Service.changeResourceRecordSets(zoneId, List.of(change(sameIdentity ? "UPSERT" : "CREATE", rrs)),
                "CloudFormation " + ctx.stackName() + "/" + resource.getLogicalId());
        if (snapshot != null) {
            resource.getAttributes().put(RECORD_UPDATE_ATTR, snapshot);
        }

        // An update that changes the identity leaves the prior record orphaned, so remove it,
        // otherwise it lingers in the zone and later blocks the zone's own delete.
        if (!sameIdentity) {
            try {
                removeSupersededRecord(ctx, priorAttributes);
            } catch (RuntimeException failure) {
                // The failed attempt's resource is dropped for the prior one, which never learns the
                // record this attempt wrote, so it is removed here.
                try {
                    removeRecord(zoneId, name, type, setIdentifier,
                            "CloudFormation undo " + resource.getLogicalId(), "NoSuchHostedZone");
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        }

        resource.setPhysicalId(name);
        resource.getAttributes().put(RECORD_ZONE_ATTR, zoneId);
        resource.getAttributes().put(RECORD_TYPE_ATTR, type);
        if (setIdentifier != null && !setIdentifier.isBlank()) {
            resource.getAttributes().put(RECORD_SET_ID_ATTR, setIdentifier);
        } else {
            resource.getAttributes().remove(RECORD_SET_ID_ATTR);
        }
    }

    /**
     * The record the update displaces and the resource's physical id and attributes before it, as
     * JSON, so a failed stack update can put them back. The record is null when the zone or the
     * record is gone.
     */
    private String recordSnapshotOf(ProvisionContext ctx, Map<String, String> priorAttributes,
                                    String writtenZoneId, String writtenName, String writtenType,
                                    String writtenSetIdentifier) {
        ObjectNode snapshot = snapshotNode(ctx.priorPhysicalId(), priorAttributes);
        // The identity this update writes, kept apart from the resource's attributes, which a failure
        // after the write may not have updated yet.
        ObjectNode written = snapshot.putObject("written");
        written.put("zoneId", writtenZoneId);
        written.put("name", writtenName);
        written.put("type", writtenType);
        written.put("setIdentifier", writtenSetIdentifier);
        ResourceRecordSet record = null;
        String zoneId = priorAttributes.get(RECORD_ZONE_ATTR);
        String type = priorAttributes.get(RECORD_TYPE_ATTR);
        if (isSet(zoneId) && isSet(ctx.priorPhysicalId()) && isSet(type) && zoneExists(zoneId)) {
            record = findRecord(zoneId, ctx.priorPhysicalId(), type, priorAttributes.get(RECORD_SET_ID_ATTR));
        }
        snapshot.set("record", record == null ? null : MAPPER.valueToTree(record));
        return snapshot.toString();
    }

    /**
     * Puts a record set back as the failed update found it: the record the update wrote is deleted
     * from its zone, and the record it displaced is written again in the zone it was in, which an
     * update that moved the record to a replaced zone leaves standing until the stack commits. In
     * one zone this is a single batch, as for a group ({@link #rollbackGroupUpdate}), so a failure
     * never leaves the record lost: one UPSERT of the displaced record when both share an identity,
     * otherwise a DELETE of the written one beside an UPSERT of the displaced one. Across two zones
     * the displaced record is written first, then the written one deleted. A zone already gone has
     * no record left to delete. Returns false when this update changed nothing,
     * and when the record it displaced was not captured (a resource from before the snapshot, a record
     * or zone already gone): the rollback cannot restore it, and deleting the current record would
     * report a restore that did not happen.
     */
    private boolean rollbackRecordSetUpdate(StackResource resource) {
        String raw = resource.getAttributes().get(RECORD_UPDATE_ATTR);
        if (raw == null) {
            return false;
        }
        JsonNode snapshot;
        try {
            snapshot = MAPPER.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the update snapshot of " + resource.getLogicalId(), e);
        }
        GroupSnapshot before = snapshotFrom(snapshot);
        ResourceRecordSet prior = snapshot.path("record").isObject()
                ? MAPPER.convertValue(snapshot.get("record"), ResourceRecordSet.class) : null;
        if (prior == null) {
            return false;
        }
        JsonNode written = snapshot.path("written");
        String comment = "CloudFormation rollback " + resource.getLogicalId();
        String priorZoneId = before.attributes().get(RECORD_ZONE_ATTR);
        String writtenZoneId = JsonNodes.asText(written.path("zoneId"), null);
        ResourceRecordSet writtenRecord = writtenZoneId != null && zoneExists(writtenZoneId)
                ? findRecord(writtenZoneId, JsonNodes.asText(written.path("name")), JsonNodes.asText(written.path("type")),
                        JsonNodes.asText(written.path("setIdentifier"), null))
                : null;
        List<Map<String, Object>> changes = new ArrayList<>();
        boolean sameZone = Objects.equals(writtenZoneId, priorZoneId);
        if (writtenRecord != null && sameZone && !Route53Service.sameRecord(writtenRecord, prior)) {
            changes.add(change("DELETE", writtenRecord));
        }
        changes.add(change("UPSERT", prior));
        route53Service.changeResourceRecordSets(priorZoneId, changes, comment);
        if (writtenRecord != null && !sameZone) {
            route53Service.changeResourceRecordSets(writtenZoneId, List.of(change("DELETE", writtenRecord)),
                    comment);
        }
        restore(resource, before);
        return true;
    }

    /**
     * The record an {@code AWS::Route53::RecordSet}, or one entry of a group's {@code RecordSets},
     * describes. {@code owner} names it in validation errors.
     */
    private ResourceRecordSet recordSet(String owner, JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "Name");
        String type = ctx.resolveOptional(props, "Type");
        // Type and Name are the schema's required properties; reject rather than write a nameless
        // or typeless record the zone would refuse.
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationError", owner + " requires Name.", 400);
        }
        if (type == null || type.isBlank()) {
            throw new AwsException("ValidationError", owner + " requires Type.", 400);
        }

        ResourceRecordSet rrs = new ResourceRecordSet();
        rrs.setName(Route53Service.normalizeName(name));
        rrs.setType(type);
        String ttl = ctx.resolveOptional(props, "TTL");
        if (ttl != null && !ttl.isBlank()) {
            // TTL is a string in the schema, so a non-numeric value is valid template JSON; reject it
            // as a ValidationError like Name and Type rather than letting a raw NumberFormatException
            // escape.
            try {
                rrs.setTtl(Long.parseLong(ttl.trim()));
            } catch (NumberFormatException e) {
                throw new AwsException("ValidationError", owner + " TTL must be an integer: " + ttl, 400);
            }
        }
        // Route 53 requires a set identifier of at least one character, so a blank one means none.
        rrs.setSetIdentifier(ctx.resolveOrDefault(props, "SetIdentifier", null));
        String multiValueAnswer = ctx.resolveOrDefault(props, "MultiValueAnswer", null);
        if (multiValueAnswer != null && !"true".equals(multiValueAnswer) && !"false".equals(multiValueAnswer)) {
            throw new AwsException("ValidationError", owner + " MultiValueAnswer must be true or false.", 400);
        }
        rrs.setMultiValueAnswer(multiValueAnswer == null ? null : Boolean.valueOf(multiValueAnswer));
        rrs.setRecords(parseResourceRecords(props, ctx));
        rrs.setAliasTarget(parseAliasTarget(props, ctx));
        rrs.setCidrRoutingConfig(parseCidrRouting(owner, props, ctx));
        rrs.setRegion(ctx.resolveOrDefault(props, "Region", null));
        rrs.setFailover(ctx.resolveOrDefault(props, "Failover", null));
        rrs.setHealthCheckId(ctx.resolveOrDefault(props, "HealthCheckId", null));
        String weight = ctx.resolveOrDefault(props, "Weight", null);
        if (weight != null) {
            try {
                rrs.setWeight(Long.parseLong(weight.trim()));
            } catch (NumberFormatException e) {
                throw new AwsException("ValidationError", owner + " Weight must be an integer: " + weight, 400);
            }
        }
        return rrs;
    }

    /**
     * Writes a group's record sets in one {@code ChangeResourceRecordSets} batch. Route 53 checks a
     * batch whole before it changes anything, so a record set that cannot be written, such as one
     * whose name another owner holds, leaves the zone as it was. Each record set is sent as a CREATE,
     * as for a single record set the stack does not own yet, and an update in the same zone first
     * DELETEs each record the group wrote last time. A zone change, a replacement in the registry
     * schema, writes the group into the new zone and leaves the old records until the update
     * commits, when {@link #completeUpdate} deletes them unless {@code UpdateReplacePolicy} is
     * {@code Retain}. A failed update puts the group back from the snapshot taken before it
     * ({@link #rollbackGroupUpdate}). {@code Ref} is the logical id, the group name AWS documents
     * ({@code MyRecordSetGroup} in its example), and {@code Fn::GetAtt Id} is the batch's change
     * ID, which {@code GetChange} reads.
     */
    private void provisionRecordSetGroup(StackResource resource, JsonNode props, ProvisionContext ctx) {
        JsonNode members = ctx.engine().resolveNodeOmittingNoValue(props != null ? props.get("RecordSets") : null);
        if (members == null || !members.isArray() || members.isEmpty()) {
            throw new AwsException("ValidationError",
                    RECORD_SET_GROUP + " requires at least one record set in RecordSets.", 400);
        }
        String zoneId = resolveGroupZoneId(props, members, ctx);
        List<ResourceRecordSet> desired = new ArrayList<>();
        for (int i = 0; i < members.size(); i++) {
            ResourceRecordSet record = recordSet(memberLabel(i), members.get(i), ctx);
            for (int j = 0; j < i; j++) {
                if (Route53Service.sameRecord(desired.get(j), record)) {
                    throw new AwsException("ValidationError", memberLabel(i)
                            + " has the Name, Type and SetIdentifier of RecordSets[" + j + "].", 400);
                }
            }
            desired.add(record);
        }
        String records = writeJson(desired);

        // A snapshot an earlier update left is stale: ContinueUpdateRollback skipped that update's
        // rollback, so the records it wrote are the group's now, and the ones it could not delete are
        // left in their zone.
        resource.getAttributes().remove(GROUP_UPDATE_ATTR);
        resource.getAttributes().remove(GROUP_CLEANUP_ATTEMPTS_ATTR);
        forgetOwedRecords(resource);
        String snapshot = ctx.isUpdate() ? snapshotOf(resource) : null;
        List<Map<String, Object>> changes = new ArrayList<>();
        if (ctx.isUpdate() && zoneId.equals(resource.getAttributes().get(RECORD_ZONE_ATTR))) {
            changes.addAll(deletionsOf(zoneId, groupRecords(resource.getAttributes())));
        }
        desired.forEach(record -> changes.add(change("CREATE", record)));
        ChangeInfo change = route53Service.changeResourceRecordSets(zoneId, changes, ctx.resolveOrDefault(props,
                "Comment", "CloudFormation " + ctx.stackName() + "/" + resource.getLogicalId()));

        resource.setPhysicalId(resource.getLogicalId());
        resource.getAttributes().put("Id", change.getId());
        resource.getAttributes().put(RECORD_ZONE_ATTR, zoneId);
        resource.getAttributes().put(GROUP_RECORDS_ATTR, records);
        if (snapshot != null) {
            resource.getAttributes().put(GROUP_UPDATE_ATTR, snapshot);
        }
    }

    /**
     * The zone a group writes into: its own {@code HostedZoneId} or {@code HostedZoneName}, or, when it
     * names neither, the one its record sets name. AWS fails a group whose record set sets the
     * {@code HostedZoneId} the group already sets, and a group is one change batch, which Route 53
     * applies to a single zone, so a record set naming another zone is refused rather than written
     * into this one.
     */
    private String resolveGroupZoneId(JsonNode props, JsonNode members, ProvisionContext ctx) {
        boolean groupSetsZoneId = isSet(ctx.resolveOptional(props, "HostedZoneId"));
        String zoneId = namesZone(props, ctx) ? resolveZoneId(RECORD_SET_GROUP, props, ctx) : null;
        for (int i = 0; i < members.size(); i++) {
            JsonNode member = members.get(i);
            if (groupSetsZoneId && isSet(ctx.resolveOptional(member, "HostedZoneId"))) {
                throw new AwsException("ValidationError",
                        memberLabel(i) + " sets HostedZoneId, which the group already sets.", 400);
            }
            if (!namesZone(member, ctx)) {
                continue;
            }
            String memberZoneId = resolveZoneId(memberLabel(i), member, ctx);
            if (zoneId == null) {
                zoneId = memberZoneId;
            } else if (!zoneId.equals(memberZoneId)) {
                throw new AwsException("ValidationError", memberLabel(i) + " is in hosted zone " + memberZoneId
                        + ", not " + zoneId + ": a record set group writes to a single hosted zone.", 400);
            }
        }
        if (zoneId == null) {
            throw new AwsException("ValidationError",
                    RECORD_SET_GROUP + " requires HostedZoneId or HostedZoneName.", 400);
        }
        return zoneId;
    }

    private static boolean namesZone(JsonNode props, ProvisionContext ctx) {
        return isSet(ctx.resolveOptional(props, "HostedZoneId")) || isSet(ctx.resolveOptional(props, "HostedZoneName"));
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    private static String memberLabel(int index) {
        return RECORD_SET_GROUP + " RecordSets[" + index + "]";
    }

    private static Map<String, Object> change(String action, ResourceRecordSet record) {
        Map<String, Object> change = new HashMap<>();
        change.put("action", action);
        change.put("rrs", record);
        return change;
    }

    /** A DELETE for each of {@code records} the zone still holds; one already gone needs none. */
    private List<Map<String, Object>> deletionsOf(String zoneId, List<ResourceRecordSet> records) {
        List<ResourceRecordSet> current = route53Service.listResourceRecordSets(zoneId, null, null, 0);
        List<Map<String, Object>> changes = new ArrayList<>();
        for (ResourceRecordSet record : records) {
            if (current.stream().anyMatch(existing -> Route53Service.sameRecord(existing, record))) {
                changes.add(change("DELETE", record));
            }
        }
        return changes;
    }

    /**
     * Deletes the records of {@code records} the zone still holds. Each DELETE names the values the
     * group wrote, so a record changed outside the stack fails the batch instead of being deleted. A
     * zone already gone has nothing left to delete.
     */
    private void deleteGroupRecords(String zoneId, List<ResourceRecordSet> records, String logicalId) {
        if (zoneId == null || zoneId.isBlank() || records.isEmpty()) {
            return;
        }
        CfnDeletes.safeDelete("Route53 record set group", logicalId, () -> {
            List<Map<String, Object>> changes = deletionsOf(zoneId, records);
            if (!changes.isEmpty()) {
                route53Service.changeResourceRecordSets(zoneId, changes, "CloudFormation delete " + logicalId);
            }
        }, "NoSuchHostedZone");
    }

    /**
     * Deletes what a group owes beyond its own records and returns the first failure, or null. The
     * records a committed zone change left in the old zone go unless {@code UpdateReplacePolicy:
     * Retain} keeps them. The records a failed zone-change rollback could not delete go only when
     * {@code deleteOwed}, which only DeleteStack's cleanup passes, while that rollback is unfinished;
     * Retain never keeps those, because no update that wrote them committed. Any other caller leaves
     * them in their zone ({@link #forgetOwedRecords}).
     */
    private RuntimeException deleteDisplacedRecords(StackResource resource, boolean deleteOwed) {
        RuntimeException failure = null;
        GroupSnapshot prior = groupSnapshot(resource);
        if (prior != null) {
            try {
                if (movedZone(resource, prior) && !retained(resource)) {
                    deleteGroupRecords(prior.attributes().get(RECORD_ZONE_ATTR), groupRecords(prior.attributes()),
                            resource.getLogicalId());
                }
                resource.getAttributes().remove(GROUP_UPDATE_ATTR);
            } catch (RuntimeException e) {
                failure = e;
            }
        }
        if (!deleteOwed) {
            forgetOwedRecords(resource);
        } else {
            try {
                deleteOwedRecords(resource);
            } catch (RuntimeException e) {
                failure = failure != null ? failure : e;
            }
        }
        return failure;
    }

    /**
     * Deletes the records a failed zone-change rollback could not delete. They stay owed when the
     * delete fails, and the failure propagates.
     */
    private void deleteOwedRecords(StackResource resource) {
        OwedRecords owed = owedRecords(resource);
        if (owed != null) {
            deleteGroupRecords(owed.zoneId(), owed.records(), resource.getLogicalId());
            resource.getAttributes().remove(GROUP_OWED_ATTR);
        }
    }

    /**
     * Leaves in their zone the records a failed rollback could not delete, once nothing will retry that
     * rollback, as AWS leaves a skipped resource's: nothing tells them apart from an identical record
     * another writer puts there later, which deleting them would take. Only ContinueUpdateRollback
     * and DeleteStack delete them; a commit, a provision or a removal of the group comes here.
     */
    private static void forgetOwedRecords(StackResource resource) {
        if (resource.getAttributes().remove(GROUP_OWED_ATTR) != null) {
            LOG.infov("Leaving in their zone the records a failed rollback of {0} could not delete",
                    resource.getLogicalId());
        }
    }

    /** Whether the group's rollback failed and was neither retried to completion nor skipped since. */
    private static boolean rollbackUnfinished(StackResource resource) {
        return "UPDATE_FAILED".equals(resource.getStatus());
    }

    /**
     * One attempt at the cleanup a group owes once an update commits ({@code deleteOwed} false) or
     * the stack is deleted, the shape {@link ReplacementCleanup} gives other types: the attempts are
     * counted on the resource, so the engine stops after its third and {@link #clearUpdate} then gives
     * up on those records.
     */
    private UpdateCleanupResult completeGroupCleanup(StackResource resource, boolean deleteOwed) {
        GroupSnapshot prior = groupSnapshot(resource);
        boolean owed = resource.getAttributes().containsKey(GROUP_OWED_ATTR);
        if (prior == null && !owed) {
            return UpdateCleanupResult.notApplicable();
        }
        boolean deletes = (prior != null && movedZone(resource, prior) && !retained(resource))
                || (owed && deleteOwed);
        RuntimeException failure = deleteDisplacedRecords(resource, deleteOwed);
        if (failure != null) {
            int attempts = Integer.parseInt(
                    resource.getAttributes().getOrDefault(GROUP_CLEANUP_ATTEMPTS_ATTR, "0")) + 1;
            resource.getAttributes().put(GROUP_CLEANUP_ATTEMPTS_ATTR, Integer.toString(attempts));
            return new UpdateCleanupResult(true, false, resource.getPhysicalId(), attempts, failure.getMessage());
        }
        resource.getAttributes().remove(GROUP_CLEANUP_ATTEMPTS_ATTR);
        return deletes ? new UpdateCleanupResult(true, true, resource.getPhysicalId(), 0, null)
                : UpdateCleanupResult.notApplicable();
    }

    /**
     * The group's physical id while a committed zone change owes the old zone's records a delete,
     * which is what the cleanup announces. Records a failed rollback left are not announced: the
     * engine asks before it says whether it commits, which never deletes them, or deletes the stack.
     */
    private static String groupCleanupPhysicalId(StackResource resource) {
        GroupSnapshot prior = groupSnapshot(resource);
        return prior != null && movedZone(resource, prior) && !retained(resource) ? resource.getPhysicalId() : null;
    }

    /**
     * Puts a group back as the failed update found it. In the same zone one batch DELETEs the records
     * the update wrote and CREATEs the ones it replaced, and the snapshot goes only once that
     * succeeded. After a zone change the group first points at its old records again, which the update
     * never touched, and then the new zone's records are deleted, as {@link ReplacementCleanup}
     * rolls a replacement back. A delete that fails leaves those records owed: ContinueUpdateRollback
     * retries it, and DeleteStack deletes them while the rollback is unfinished. A skip keeps the group
     * matching the template it rolls back to and leaves those records in their zone, as anything else
     * that moves the stack on does.
     */
    private boolean rollbackGroupUpdate(StackResource resource) {
        GroupSnapshot prior = groupSnapshot(resource);
        if (prior == null) {
            // A retried rollback: the group already names its old records, and only the records the
            // failed one could not delete are left to it.
            deleteOwedRecords(resource);
            return true;
        }
        String zoneId = resource.getAttributes().get(RECORD_ZONE_ATTR);
        List<ResourceRecordSet> written = groupRecords(resource.getAttributes());
        if (movedZone(resource, prior)) {
            restore(resource, prior);
            try {
                deleteGroupRecords(zoneId, written, resource.getLogicalId());
            } catch (RuntimeException failure) {
                writeOwedRecords(resource, new OwedRecords(zoneId, written));
                throw failure;
            }
        } else {
            List<Map<String, Object>> changes = deletionsOf(zoneId, written);
            groupRecords(prior.attributes()).forEach(record -> changes.add(change("CREATE", record)));
            route53Service.changeResourceRecordSets(zoneId, changes,
                    "CloudFormation rollback " + resource.getLogicalId());
            restore(resource, prior);
        }
        return true;
    }

    private static void restore(StackResource resource, GroupSnapshot prior) {
        resource.setPhysicalId(prior.physicalId());
        resource.getAttributes().clear();
        resource.getAttributes().putAll(prior.attributes());
    }

    /**
     * Deletes a group's records, after the old zone's records an unfinished zone change left. DeleteStack's
     * cleanup has already dealt with the records a failed rollback left; a removal leaves them.
     */
    private void deleteRecordSetGroup(StackResource resource) {
        RuntimeException failure = deleteDisplacedRecords(resource, false);
        if (failure != null) {
            throw failure;
        }
        deleteGroupRecords(resource.getAttributes().get(RECORD_ZONE_ATTR), groupRecords(resource.getAttributes()),
                resource.getLogicalId());
    }

    /**
     * Whether the update a snapshot describes moved the group to another zone. A stub an older Floci
     * left in place of a group wrote no zone, so replacing it is not a move.
     */
    private static boolean movedZone(StackResource resource, GroupSnapshot prior) {
        String priorZoneId = prior.attributes().get(RECORD_ZONE_ATTR);
        return priorZoneId != null && !priorZoneId.equals(resource.getAttributes().get(RECORD_ZONE_ATTR));
    }

    private static boolean retained(StackResource resource) {
        return "Retain".equals(resource.getUpdateReplacePolicy());
    }

    /** A group's or record set's physical id and attributes before an update. */
    private record GroupSnapshot(String physicalId, Map<String, String> attributes) {
    }

    /** Records a failed update wrote into {@code zoneId} that its rollback could not delete. */
    private record OwedRecords(String zoneId, List<ResourceRecordSet> records) {
    }

    private static String snapshotOf(StackResource resource) {
        return snapshotNode(resource.getPhysicalId(), resource.getAttributes()).toString();
    }

    /** The physical id and attributes every update snapshot keeps; a record set's adds its own fields. */
    private static ObjectNode snapshotNode(String physicalId, Map<String, String> attributes) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("physicalId", physicalId);
        snapshot.set("attributes", MAPPER.valueToTree(attributes));
        return snapshot;
    }

    private static GroupSnapshot snapshotFrom(JsonNode snapshot) {
        return new GroupSnapshot(JsonNodes.asText(snapshot.path("physicalId"), null),
                MAPPER.convertValue(snapshot.path("attributes"), ATTRIBUTES));
    }

    /** What the group had before the update in flight, or null when none is. */
    private static GroupSnapshot groupSnapshot(StackResource resource) {
        String raw = resource.getAttributes().get(GROUP_UPDATE_ATTR);
        if (raw == null) {
            return null;
        }
        try {
            return snapshotFrom(MAPPER.readTree(raw));
        } catch (JacksonException | IllegalArgumentException e) {
            throw new IllegalStateException("Could not read the update snapshot of " + resource.getLogicalId(), e);
        }
    }

    private static OwedRecords owedRecords(StackResource resource) {
        String raw = resource.getAttributes().get(GROUP_OWED_ATTR);
        if (raw == null) {
            return null;
        }
        try {
            JsonNode owed = MAPPER.readTree(raw);
            return new OwedRecords(JsonNodes.asText(owed.path("zoneId")), MAPPER.convertValue(owed.path("records"), RECORDS));
        } catch (JacksonException | IllegalArgumentException e) {
            throw new IllegalStateException(
                    "Could not read the records " + resource.getLogicalId() + " owes a delete", e);
        }
    }

    private static void writeOwedRecords(StackResource resource, OwedRecords owed) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("zoneId", owed.zoneId());
        node.set("records", MAPPER.valueToTree(owed.records()));
        resource.getAttributes().put(GROUP_OWED_ATTR, node.toString());
    }

    private static List<ResourceRecordSet> groupRecords(Map<String, String> attributes) {
        String raw = attributes.get(GROUP_RECORDS_ATTR);
        if (raw == null) {
            return List.of();
        }
        try {
            return MAPPER.readValue(raw, RECORDS);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the records of a Route 53 record set group", e);
        }
    }

    private static String writeJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not record a Route 53 record set group", e);
        }
    }

    /**
     * Whether the last provision of this resource wrote the same record identity: zone, Name, Type
     * and SetIdentifier. Names are compared fully qualified, so a change that only adds or drops the
     * trailing dot is the same record. Reads the prior identity from the attributes the last
     * provision recorded plus the prior physical id (the prior Name). False on create.
     */
    private static boolean isPriorIdentity(ProvisionContext ctx, Map<String, String> priorAttributes,
                                           String zoneId, String name, String type, String setIdentifier) {
        return ctx.isUpdate()
                && zoneId.equals(priorAttributes.get(RECORD_ZONE_ATTR))
                && Route53Service.normalizeRecordName(name)
                        .equals(Route53Service.normalizeRecordName(ctx.priorPhysicalId()))
                && type.equals(priorAttributes.get(RECORD_TYPE_ATTR))
                && Objects.equals(priorAttributes.get(RECORD_SET_ID_ATTR), setIdentifier);
    }

    /**
     * Removes the record a prior provision wrote, once this update has changed the record's
     * identity. Reads the prior identity from the attributes the last provision recorded plus the
     * prior physical id (the prior Name). A no-op on create, and when no prior zone or type was
     * recorded.
     */
    private void removeSupersededRecord(ProvisionContext ctx, Map<String, String> priorAttributes) {
        if (!ctx.isUpdate()) {
            return;
        }
        String priorZoneId = priorAttributes.get(RECORD_ZONE_ATTR);
        String priorName = ctx.priorPhysicalId();
        String priorType = priorAttributes.get(RECORD_TYPE_ATTR);
        String priorSetId = priorAttributes.get(RECORD_SET_ID_ATTR);
        if (priorZoneId == null || priorZoneId.isBlank() || priorName == null || priorName.isBlank()
                || priorType == null || priorType.isBlank()) {
            return;
        }
        removeRecord(priorZoneId, priorName, priorType, priorSetId, "CloudFormation supersede",
                "NoSuchHostedZone", "InvalidChangeBatch");
    }

    /**
     * The hosted zone the record belongs to: {@code HostedZoneId} when given (a Ref resolves to the
     * real zone id), otherwise the zone matching {@code HostedZoneName}. One of the two is required,
     * since a record cannot be written without a zone. {@code owner} names the record in errors.
     */
    private String resolveZoneId(String owner, JsonNode props, ProvisionContext ctx) {
        String zoneId = ctx.resolveOptional(props, "HostedZoneId");
        if (zoneId != null && !zoneId.isBlank()) {
            return zoneId;
        }
        String zoneName = ctx.resolveOptional(props, "HostedZoneName");
        if (zoneName != null && !zoneName.isBlank()) {
            return zoneIdByName(owner, zoneName);
        }
        throw new AwsException("ValidationError", owner + " requires HostedZoneId or HostedZoneName.", 400);
    }

    /**
     * The id of the single hosted zone whose name equals {@code zoneName}. {@code listHostedZonesByName}
     * is a starts-at paginator, so it must be filtered to an exact match rather than trusting the first
     * result, or a record lands in whatever zone happens to sort at or after the name. AWS rejects the
     * stack both when no zone matches and when more than one carries the name, so only a single match
     * resolves.
     */
    private String zoneIdByName(String owner, String zoneName) {
        String normalized = Route53Service.normalizeRecordName(zoneName);
        List<HostedZone> matches = route53Service.listHostedZonesByName(zoneName, 0).stream()
                .filter(zone -> normalized.equals(Route53Service.normalizeRecordName(zone.getName())))
                .toList();
        if (matches.size() == 1) {
            return matches.get(0).getId();
        }
        throw new AwsException("InvalidChangeBatch", matches.isEmpty()
                ? owner + " references HostedZoneName " + zoneName + " but no such hosted zone exists."
                : owner + " HostedZoneName " + zoneName + " matches more than one hosted zone; use HostedZoneId.", 400);
    }

    private List<ResourceRecord> parseResourceRecords(JsonNode props, ProvisionContext ctx) {
        List<ResourceRecord> records = new ArrayList<>();
        for (String value : ctx.resolveStringList(props, "ResourceRecords")) {
            if (value != null && !value.isBlank()) {
                records.add(new ResourceRecord(value));
            }
        }
        return records;
    }

    private static CidrRoutingConfig parseCidrRouting(String owner, JsonNode props, ProvisionContext ctx) {
        JsonNode node = ctx.engine().resolveNodeOmittingNoValue(props.get("CidrRoutingConfig"));
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        String collectionId = JsonNodes.asText(node.path("CollectionId"), null);
        String locationName = JsonNodes.asText(node.path("LocationName"), null);
        if (collectionId == null || locationName == null) {
            throw new AwsException("ValidationError",
                    owner + " CidrRoutingConfig requires CollectionId and LocationName.", 400);
        }
        return new CidrRoutingConfig(collectionId, locationName);
    }

    private AliasTarget parseAliasTarget(JsonNode props, ProvisionContext ctx) {
        JsonNode node = ctx.engine().resolveNode(props != null ? props.get("AliasTarget") : null);
        if (node == null || node.isNull() || !node.isObject()) {
            return null;
        }
        AliasTarget target = new AliasTarget();
        target.setDnsName(JsonNodes.asText(node.path("DNSName"), null));
        target.setHostedZoneId(JsonNodes.asText(node.path("HostedZoneId"), null));
        target.setEvaluateTargetHealth(JsonNodes.asBoolean(node.path("EvaluateTargetHealth"), false));
        return target;
    }

    /**
     * Creates the health check, or updates it in place on a stack update. {@code Type},
     * {@code RequestInterval} and {@code MeasureLatency} are create-only, so an update that changes
     * one creates a new check; the displaced check is deleted once the update commits, or kept
     * under {@code UpdateReplacePolicy: Retain}, through {@link ReplacementCleanup}. An in-place
     * update first snapshots the check's configuration and tags, so a failed stack update can put
     * them back. {@code Ref} and {@code Fn::GetAtt HealthCheckId} are the health check id.
     */
    private void provisionHealthCheck(StackResource resource, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        resource.getAttributes().remove(CfnRollback.HEALTH_CHECK_UPDATE_SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(resource);
        }
        Map<String, String> attributesBefore = Map.copyOf(resource.getAttributes());

        JsonNode resolved = ctx.engine().resolveNode(props);
        JsonNode configNode = resolved != null ? resolved.path("HealthCheckConfig") : null;
        if (configNode == null || !configNode.isObject()) {
            throw new AwsException("ValidationError",
                    "AWS::Route53::HealthCheck requires HealthCheckConfig.", 400);
        }
        HealthCheckConfig config = parseHealthCheckConfig(configNode);
        String createOnly = createOnlyValues(configNode);
        Map<String, String> tags = new LinkedHashMap<>();
        parseTags(resolved.path("HealthCheckTags")).forEach(tag -> tags.put(tag.get("Key"), tag.get("Value")));

        String priorId = ctx.isUpdate() ? ctx.priorPhysicalId() : null;
        HealthCheck prior = priorId != null ? findHealthCheck(priorId) : null;
        String id;
        if (prior != null && createOnly.equals(priorCreateOnlyValues(resource, prior))) {
            id = priorId;
            snapshotBeforeUpdate(resource, prior);
            try {
                route53Service.updateHealthCheck(id, config);
                reconcileHealthCheckTags(id, tags);
            } catch (RuntimeException failure) {
                unwindHealthCheckUpdate(resource, id, failure);
                throw failure;
            }
        } else {
            String callerReference = ctx.stackName() + "/" + resource.getLogicalId() + "/" + UUID.randomUUID();
            id = route53Service.createHealthCheck(callerReference, config, configNode.toString()).getId();
            try {
                reconcileHealthCheckTags(id, tags);
            } catch (RuntimeException failure) {
                // The check this provision created is not yet the resource's, so nothing else removes it.
                try {
                    route53Service.deleteHealthCheck(id);
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        }

        resource.setPhysicalId(id);
        resource.getAttributes().put("HealthCheckId", id);
        resource.getAttributes().put(HEALTH_CHECK_CREATE_ONLY_ATTR, createOnly);
        ReplacementCleanup.record(resource, ctx, attributesBefore);
    }

    private HealthCheck findHealthCheck(String id) {
        try {
            return route53Service.getHealthCheck(id);
        } catch (AwsException e) {
            if (!"NoSuchHealthCheck".equals(e.getErrorCode())) {
                throw e;
            }
            return null;
        }
    }

    private void reconcileHealthCheckTags(String id, Map<String, String> desired) {
        List<String> stale = ProvisionContext.staleTagKeys(
                route53Service.listTagsForResource("healthcheck", id), desired);
        List<Map<String, String>> add = new ArrayList<>();
        desired.forEach((key, value) -> add.add(Map.of("Key", key, "Value", value)));
        if (!add.isEmpty() || !stale.isEmpty()) {
            route53Service.changeTagsForResource("healthcheck", id, add, stale);
        }
    }

    /** The template's create-only members, as text, so a change to any of them is a replacement. */
    private static String createOnlyValues(JsonNode configNode) {
        ObjectNode values = MAPPER.createObjectNode();
        for (String member : HEALTH_CHECK_CREATE_ONLY) {
            JsonNode value = configNode.get(member);
            if (value == null || value.isNull() || value.isMissingNode()) {
                values.putNull(member);
            } else {
                values.put(member, JsonNodes.asText(value));
            }
        }
        return values.toString();
    }

    /**
     * The create-only members the check was provisioned with. A check provisioned before they were
     * recorded falls back to what the check itself holds, which has no {@code MeasureLatency}.
     */
    private static String priorCreateOnlyValues(StackResource resource, HealthCheck prior) {
        String recorded = resource.getAttributes().get(HEALTH_CHECK_CREATE_ONLY_ATTR);
        if (recorded != null) {
            return recorded;
        }
        ObjectNode values = MAPPER.createObjectNode();
        values.put("Type", prior.getConfig().getType());
        Integer interval = prior.getConfig().getRequestInterval();
        if (interval == null) {
            values.putNull("RequestInterval");
        } else {
            values.put("RequestInterval", String.valueOf(interval));
        }
        values.putNull("MeasureLatency");
        return values.toString();
    }

    /** Keeps the check's configuration and tags before an in-place update changes them. */
    private void snapshotBeforeUpdate(StackResource resource, HealthCheck prior) {
        HealthCheckConfig config = prior.getConfig();
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("id", prior.getId());
        ObjectNode saved = snapshot.putObject("config");
        saved.put("Type", config.getType());
        saved.put("IPAddress", config.getIpAddress());
        saved.put("Port", config.getPort());
        saved.put("ResourcePath", config.getResourcePath());
        saved.put("FullyQualifiedDomainName", config.getFullyQualifiedDomainName());
        saved.put("RequestInterval", config.getRequestInterval());
        saved.put("FailureThreshold", config.getFailureThreshold());
        ObjectNode savedTags = snapshot.putObject("tags");
        route53Service.listTagsForResource("healthcheck", prior.getId()).forEach(savedTags::put);
        resource.getAttributes().put(CfnRollback.HEALTH_CHECK_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    /**
     * An in-place update that changed the check and then failed undoes itself, as
     * {@code CloudWatchDashboardCfnProvisioner} does: the engine puts back the resource the stack
     * held before the attempt, which never carried this snapshot, so the rollback walker would
     * otherwise skip the restore.
     */
    private void unwindHealthCheckUpdate(StackResource resource, String id, RuntimeException failure) {
        try {
            rollbackUpdate(resource);
            resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
        } catch (RuntimeException unwindFailure) {
            resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                    "Could not roll back the update of health check " + id + ": " + unwindFailure.getMessage());
            if (unwindFailure != failure) {
                failure.addSuppressed(unwindFailure);
            }
        }
    }

    private static HealthCheckConfig parseHealthCheckConfig(JsonNode node) {
        String type = JsonNodes.asText(node.path("Type"), null);
        if (type == null || type.isBlank()) {
            throw new AwsException("ValidationError",
                    "AWS::Route53::HealthCheck HealthCheckConfig requires Type.", 400);
        }
        if (!HEALTH_CHECK_TYPES.contains(type)) {
            throw new AwsException("ValidationError",
                    "AWS::Route53::HealthCheck HealthCheckConfig Type must be one of "
                            + String.join(", ", HEALTH_CHECK_TYPES) + ": " + type, 400);
        }
        HealthCheckConfig config = new HealthCheckConfig();
        config.setType(type);
        config.setIpAddress(JsonNodes.asText(node.path("IPAddress"), null));
        config.setPort(integerMember(node, "Port"));
        config.setResourcePath(JsonNodes.asText(node.path("ResourcePath"), null));
        config.setFullyQualifiedDomainName(JsonNodes.asText(node.path("FullyQualifiedDomainName"), null));
        config.setRequestInterval(integerMember(node, "RequestInterval"));
        config.setFailureThreshold(integerMember(node, "FailureThreshold"));
        return config;
    }

    private static HealthCheckConfig configFromSnapshot(JsonNode node) {
        HealthCheckConfig config = new HealthCheckConfig();
        config.setType(JsonNodes.asText(node.path("Type"), null));
        config.setIpAddress(JsonNodes.asText(node.path("IPAddress"), null));
        config.setPort(node.hasNonNull("Port") ? JsonNodes.asInt(node.get("Port"), 0) : null);
        config.setResourcePath(JsonNodes.asText(node.path("ResourcePath"), null));
        config.setFullyQualifiedDomainName(JsonNodes.asText(node.path("FullyQualifiedDomainName"), null));
        config.setRequestInterval(node.hasNonNull("RequestInterval") ? JsonNodes.asInt(node.get("RequestInterval"), 0) : null);
        config.setFailureThreshold(node.hasNonNull("FailureThreshold") ? JsonNodes.asInt(node.get("FailureThreshold"), 0) : null);
        return config;
    }

    private static Integer integerMember(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || value.isNull()) {
            return null;
        }
        try {
            return Integer.parseInt(JsonNodes.asText(value).trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError",
                    "AWS::Route53::HealthCheck " + name + " must be an integer: " + JsonNodes.asText(value), 400);
        }
    }

    /**
     * Creates the zone, or updates it in place. {@code Name} and {@code DelegationSetId} are
     * create-only, so an update whose change set says {@code Replacement} creates a new zone; the
     * displaced zone is deleted once the update commits, or put back when it rolls back, through
     * {@link ReplacementCleanup}. AWS refuses to delete a zone that still holds records beyond the
     * default NS and SOA, and so does {@link Route53Service#deleteHostedZone}: the cleanup then
     * retries and gives up as for any displaced entity.
     */
    private void provisionHostedZone(StackResource resource, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(resource);
        }
        Map<String, String> attributesBefore = Map.copyOf(resource.getAttributes());
        String name = ctx.resolveOptional(props, "Name");
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("AWS::Route53::HostedZone requires Name");
        }

        JsonNode resolved = ctx.engine().resolveNode(props);
        String comment = JsonNodes.asText(resolved.path("HostedZoneConfig").path("Comment"), null);
        List<VpcAssociation> vpcs = parseVpcs(resolved.path("VPCs"));
        String declaredDelegationSet = ctx.resolveOptional(props, "DelegationSetId");
        String delegationSetId = isSet(declaredDelegationSet) ? declaredDelegationSet : null;
        String callerReference = ctx.stackName() + "/" + resource.getLogicalId();
        boolean isTrackedZoneMissing = resource.getPhysicalId() != null
                && !zoneExists(resource.getPhysicalId());
        // The engine's change decides, as for the change set's Replacement. A tracked zone that is gone
        // is recreated below, not replaced: there is nothing to delete or put back.
        String priorZoneId = resource.getPhysicalId();
        boolean replacing = ctx.isUpdate() && priorZoneId != null && !isTrackedZoneMissing
                && ctx.changes(HOSTED_ZONE, props).requiresReplacement();
        if (replacing) {
            // The displaced zone keeps its caller reference, so the new one needs its own.
            callerReference = callerReference + "/" + UUID.randomUUID();
            resource.setPhysicalId(null);
        }
        if (isTrackedZoneMissing) {
            // The tracked physical ID may be a leftover from the retired monolith's HostedZone
            // stub, which minted a random Z-id with zero Route53Service backing (see commit
            // 76228741d). There is no real zone behind it to migrate, so recreate rather than
            // fail the update and roll back the stack.
            resource.setPhysicalId(null);
        }

        final String id;
        final boolean createdHere = resource.getPhysicalId() == null;
        if (createdHere) {
            // CreateHostedZone only accepts a single VPC (a private zone becomes
            // resolvable from that VPC immediately); any further VPCs in the CFN
            // template's list are wired in afterward via AssociateVPCWithHostedZone,
            // matching how a real CloudFormation update converges an existing zone.
            VpcAssociation firstVpc = vpcs.isEmpty() ? null : vpcs.get(0);
            Route53Service.CreateZoneResult created;
            try {
                created = delegationSetId == null
                        ? route53Service.createHostedZone(name, callerReference, comment, firstVpc)
                        : route53Service.createHostedZone(name, callerReference, comment, firstVpc,
                                delegationSetId);
            } catch (RuntimeException e) {
                if (replacing) {
                    // Nothing was created, so the resource still is the prior zone.
                    resource.setPhysicalId(priorZoneId);
                }
                throw e;
            }
            id = created.zone().getId();
            // Record the physical ID before any follow-up call that can fail: once the
            // zone exists, the stack engine must be able to track and clean it up even
            // if a later VPC association or tag write throws. Marking it rollback-owned
            // too means a CREATE_FAILED status from that later failure still gets cleaned
            // up during stack-create rollback, which keys off that attribute rather than
            // physicalId alone (see CfnRollback.ROLLBACK_OWNED_ATTR).
            resource.setPhysicalId(id);
        } else {
            id = resource.getPhysicalId();
            for (VpcAssociation vpc : vpcs) {
                route53Service.associateVpcWithHostedZone(id, vpc, comment);
            }
        }

        CfnRollback.guarded(resource, ctx, createdHere, () -> {
            // The generic update-rollback restores the previous resource and never learns the
            // new zone's ID, so the zone created here is deleted here. Delete first: if it
            // fails, the physical id stays on the new zone for the orphan record.
            route53Service.deleteHostedZone(id);
            resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
            if (replacing) {
                resource.setPhysicalId(priorZoneId);
                restoreZoneAttributes(resource, attributesBefore);
            }
        }, () -> { }, () -> {
            for (int i = 1; createdHere && i < vpcs.size(); i++) {
                route53Service.associateVpcWithHostedZone(id, vpcs.get(i), comment);
            }
            resource.setPhysicalId(id);
            resource.getAttributes().put("Id", id);
            resource.getAttributes().put("NameServers",
                    String.join(",", route53Service.getAssignedNameServers(id)));

            List<Map<String, String>> tags = parseTags(resolved.path("HostedZoneTags"));
            if (!tags.isEmpty()) {
                route53Service.changeTagsForResource("hostedzone", id, tags, List.of());
            }
        });
        ReplacementCleanup.record(resource, ctx, attributesBefore, replacing);
    }

    /** Puts back the attributes the new zone overwrote, so the resource describes the prior zone again. */
    private static void restoreZoneAttributes(StackResource resource, Map<String, String> before) {
        for (String key : List.of("Id", "NameServers")) {
            if (before.containsKey(key)) {
                resource.getAttributes().put(key, before.get(key));
            } else {
                resource.getAttributes().remove(key);
            }
        }
    }

    private boolean zoneExists(String id) {
        try {
            route53Service.getHostedZone(id);
            return true;
        } catch (AwsException e) {
            if (!"NoSuchHostedZone".equals(e.getErrorCode())) {
                throw e;
            }
            return false;
        }
    }

    /**
     * The deleter for a displaced entity or a rolled-back replacement. A zone that is already gone
     * counts as deleted, as AWS's cleanup of a replaced resource does; the stack delete keeps
     * {@link #delete(String, String, String)}, which reports it.
     */
    private void deleteDisplaced(String resourceType, String physicalId, String region) {
        if (HOSTED_ZONE.equals(resourceType)) {
            CfnDeletes.safeDelete("Route53 hosted zone", physicalId,
                    () -> route53Service.deleteHostedZone(physicalId), "NoSuchHostedZone");
        } else {
            delete(resourceType, physicalId, region);
        }
    }

    /** The types whose replacing update is cleaned up through {@link ReplacementCleanup}. */
    private static boolean replacesWithCleanup(StackResource resource) {
        return HEALTH_CHECK.equals(resource.getResourceType()) || HOSTED_ZONE.equals(resource.getResourceType());
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        if (RECORD_SET_GROUP.equals(resource.getResourceType())) {
            GroupSnapshot prior = groupSnapshot(resource);
            return prior != null && movedZone(resource, prior);
        }
        return replacesWithCleanup(resource) && ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        if (RECORD_SET_GROUP.equals(resource.getResourceType())) {
            return groupCleanupPhysicalId(resource);
        }
        return replacesWithCleanup(resource) ? ReplacementCleanup.cleanupPhysicalId(resource) : null;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        if (RECORD_SET_GROUP.equals(resource.getResourceType())) {
            return completeGroupCleanup(resource, false);
        }
        if (RECORD_SET.equals(resource.getResourceType())) {
            // The update committed, so there is nothing left to roll back.
            resource.getAttributes().remove(RECORD_UPDATE_ATTR);
            return UpdateCleanupResult.notApplicable();
        }
        return replacesWithCleanup(resource)
                ? ReplacementCleanup.complete(resource, this::deleteDisplaced) : UpdateCleanupResult.notApplicable();
    }

    /**
     * DeleteStack's cleanup also deletes the records a failed zone-change rollback of a group could not
     * delete, while that rollback is unfinished. A commit's cleanup never does: a nested stack's child
     * can commit while its own rollback is still unfinished.
     */
    @Override
    public UpdateCleanupResult completeDeleteCleanup(StackResource resource) {
        return RECORD_SET_GROUP.equals(resource.getResourceType())
                ? completeGroupCleanup(resource, rollbackUnfinished(resource)) : completeUpdate(resource);
    }

    /**
     * The engine calls this once a cleanup completed or gave up. A group then forgets the records it
     * could not delete, as {@link ReplacementCleanup#clear} forgets a displaced entity: they stay in
     * their zone, outside the stack.
     */
    @Override
    public void clearUpdate(StackResource resource) {
        if (HOSTED_ZONE.equals(resource.getResourceType())) {
            ReplacementCleanup.clear(resource);
        } else if (HEALTH_CHECK.equals(resource.getResourceType())) {
            resource.getAttributes().remove(CfnRollback.HEALTH_CHECK_UPDATE_SNAPSHOT_ATTR);
            ReplacementCleanup.clear(resource);
        } else if (RECORD_SET_GROUP.equals(resource.getResourceType())) {
            resource.getAttributes().remove(GROUP_UPDATE_ATTR);
            resource.getAttributes().remove(GROUP_OWED_ATTR);
            resource.getAttributes().remove(GROUP_CLEANUP_ATTEMPTS_ATTR);
        }
    }

    /**
     * A health check replacement is undone through the cleanup record, and an in-place update from
     * the snapshot taken before it. With neither on the resource the provision failed before it
     * changed anything. A record set group and a record set are put back from the snapshot their
     * update kept. A hosted zone's replacement is undone through the cleanup record, and its other
     * updates keep the engine's default.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (RECORD_SET_GROUP.equals(resource.getResourceType())) {
            return rollbackGroupUpdate(resource);
        }
        if (RECORD_SET.equals(resource.getResourceType())) {
            return rollbackRecordSetUpdate(resource);
        }
        if (HOSTED_ZONE.equals(resource.getResourceType())) {
            return ReplacementCleanup.rollback(resource, this::deleteDisplaced);
        }
        if (!HEALTH_CHECK.equals(resource.getResourceType())) {
            return false;
        }
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        // Spent only once the restore succeeded, so a restore that throws can be retried.
        String raw = resource.getAttributes().get(CfnRollback.HEALTH_CHECK_UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return true;
        }
        JsonNode snapshot;
        try {
            snapshot = MAPPER.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the health check update snapshot for "
                    + resource.getLogicalId(), e);
        }
        String id = JsonNodes.asText(snapshot.path("id"));
        route53Service.updateHealthCheck(id, configFromSnapshot(snapshot.path("config")));
        Map<String, String> tags = new LinkedHashMap<>();
        snapshot.path("tags").properties().iterator().forEachRemaining(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue())));
        reconcileHealthCheckTags(id, tags);
        resource.getAttributes().remove(CfnRollback.HEALTH_CHECK_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    /**
     * A record set's delete needs the zone id and type recorded at create time to build a matching
     * DELETE change; the physical id alone only carries the name. A group's needs the records it
     * wrote. The zone-backed types fall through to the id-only overload.
     */
    @Override
    public void delete(StackResource resource, String region) {
        if (RECORD_SET.equals(resource.getResourceType())) {
            deleteRecordSet(resource);
        } else if (RECORD_SET_GROUP.equals(resource.getResourceType())) {
            deleteRecordSetGroup(resource);
        } else {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case "AWS::Route53::HostedZone" -> route53Service.deleteHostedZone(physicalId);
            case "AWS::Route53::HealthCheck" -> CfnDeletes.safeDelete("Route53 health check", physicalId,
                    () -> route53Service.deleteHealthCheck(physicalId), "NoSuchHealthCheck");
            // The record's zone and type live on the StackResource, not the physical id, so the
            // id-only path has nothing to match a DELETE change against; delete(resource, region)
            // is the real removal.
            case "AWS::Route53::RecordSet", "AWS::Route53::RecordSetGroup" -> LOG.warnv(
                    "No delete from the physical id alone for resource type {0}: {1} is removed via "
                            + "delete(resource, region).", resourceType, physicalId);
            default -> throw new IllegalStateException(
                    "Route53CfnProvisioner received an unsupported type: " + resourceType);
        }
    }

    private void deleteRecordSet(StackResource resource) {
        Map<String, String> attributes = resource.getAttributes() != null
                ? resource.getAttributes() : Map.of();
        String zoneId = attributes.get(RECORD_ZONE_ATTR);
        String type = attributes.get(RECORD_TYPE_ATTR);
        String name = resource.getPhysicalId();
        if (zoneId == null || zoneId.isBlank() || type == null || type.isBlank()
                || name == null || name.isBlank()) {
            // A record from before this write path stored no zone, so there is nothing to remove.
            LOG.warnv("No stored zone for Route53 record {0}; nothing to delete.", resource.getLogicalId());
            return;
        }
        String setIdentifier = attributes.get(RECORD_SET_ID_ATTR);
        // Removing a record the zone no longer has is a no-op, and a zone already gone tolerated; any
        // other failure must reach the stack as DELETE_FAILED.
        removeRecord(zoneId, name, type, setIdentifier, "CloudFormation delete " + resource.getLogicalId(),
                "NoSuchHostedZone", "InvalidChangeBatch");
    }

    /**
     * Removes a record by its identity; a record already gone is a no-op. A zone still
     * holding the record blocks its own delete, so a superseded or deleted record must actually go.
     * Only the {@code tolerated} error codes pass, so a refused DELETE (a record changed outside the
     * stack) fails the caller unless it lists that code.
     */
    private void removeRecord(String zoneId, String name, String type, String setIdentifier, String comment,
                              String... tolerated) {
        CfnDeletes.safeDelete("Route53 record set", name + " " + type, () -> {
            ResourceRecordSet existing = findRecord(zoneId, name, type, setIdentifier);
            if (existing == null) {
                return;
            }
            route53Service.changeResourceRecordSets(zoneId, List.of(change("DELETE", existing)), comment);
        }, tolerated);
    }

    /**
     * The physical id keeps the name as the template wrote it, so the lookup matches by Route 53's
     * record identity, which ignores the trailing dot. An earlier version stored that name as written
     * and could leave another owner's copy in the other form beside it, so prefer the exact name.
     */
    private ResourceRecordSet findRecord(String zoneId, String name, String type, String setIdentifier) {
        ResourceRecordSet wanted = new ResourceRecordSet();
        wanted.setName(name);
        wanted.setType(type);
        wanted.setSetIdentifier(setIdentifier);
        List<ResourceRecordSet> matches = route53Service.listResourceRecordSets(zoneId, null, null, 0).stream()
                .filter(rrs -> Route53Service.sameRecord(rrs, wanted))
                .toList();
        return matches.stream()
                .filter(rrs -> rrs.getName().equals(name))
                .findFirst()
                .orElse(matches.isEmpty() ? null : matches.get(0));
    }

    private List<VpcAssociation> parseVpcs(JsonNode node) {
        List<VpcAssociation> vpcs = new ArrayList<>();
        if (node.isArray()) {
            for (JsonNode item : node) {
                String id = JsonNodes.asText(item.path("VPCId"), null);
                String region = JsonNodes.asText(item.path("VPCRegion"), null);
                if (id == null || id.isBlank() || region == null || region.isBlank()) {
                    // AWS requires both fields on every VPCs entry; silently dropping an
                    // incomplete one would create an unassociated public zone while the
                    // stack still reports CREATE_COMPLETE.
                    throw new IllegalArgumentException(
                            "AWS::Route53::HostedZone VPCs entries require both VPCId and VPCRegion");
                }
                vpcs.add(new VpcAssociation(id, region));
            }
        }
        return vpcs;
    }

    private List<Map<String, String>> parseTags(JsonNode node) {
        List<Map<String, String>> tags = new ArrayList<>();
        if (node.isArray()) {
            for (JsonNode item : node) {
                String key = JsonNodes.asText(item.path("Key"), null);
                // Matches ProvisionContext.resolveTags: a blank key is skipped rather than
                // persisted, since Route53Service.changeTagsForResource would otherwise write
                // a tag AWS itself would reject for having an empty key.
                if (key != null && !key.isBlank()) {
                    tags.add(Map.of("Key", key, "Value", JsonNodes.asText(item.path("Value"), "")));
                }
            }
        }
        return tags;
    }
}
