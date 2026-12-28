package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.redshift.RedshiftDynamoDbZeroEtlConsumer;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.Integration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoField;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Redshift::Integration} through Redshift's integration calls, so a DynamoDB zero-ETL
 * integration replicates and an S3 event integration feeds its COPY jobs as one made by CreateIntegration does.
 * {@code Ref} is the integration's ARN, and {@code IntegrationArn} and {@code CreateTime} are its attributes.
 * {@code SourceArn}, {@code TargetArn}, {@code KMSKeyId} and {@code AdditionalEncryptionContext} are create-only,
 * so a change to one makes a new integration and the old one is deleted once the update commits. A new
 * {@code IntegrationName} renames the integration through ModifyIntegration and {@code Tags} are added and
 * removed in place, as AWS's resource handler does: a template with no name gets a generated one, and one that
 * drops its name keeps the name the integration has. A rolled-back update puts the name and the tags back.
 */
@ApplicationScoped
public class RedshiftIntegrationCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Redshift::Integration";
    static final String SNAPSHOT_ATTR = "__FlociRedshiftIntegrationUpdateSnapshot";
    private static final int NAME_MAX_LENGTH = 63;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final DateTimeFormatter CREATE_TIME_SECONDS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final RedshiftService redshift;
    private final RedshiftDynamoDbZeroEtlConsumer zeroEtlConsumer;

    @Inject
    public RedshiftIntegrationCfnProvisioner(RedshiftService redshift,
                                             RedshiftDynamoDbZeroEtlConsumer zeroEtlConsumer) {
        this.redshift = redshift;
        this.zeroEtlConsumer = zeroEtlConsumer;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(resource);
        }
        // Read before anything changes, so a template that cannot be read changes nothing.
        String sourceArn = ctx.resolveRequired(props, "SourceArn", TYPE);
        String targetArn = ctx.resolveRequired(props, "TargetArn", TYPE);
        String name = ctx.resolveOptional(props, "IntegrationName");
        String kmsKeyId = ctx.resolveOptionalWritten(props, "KMSKeyId");
        Map<String, String> declaredContext = ctx.resolveStringMap(props, "AdditionalEncryptionContext", TYPE);
        Map<String, String> encryptionContext = declaredContext == null ? new LinkedHashMap<>() : declaredContext;
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        // A stack from before this type had a provisioner holds the dispatcher's stub, which names no integration.
        boolean stub = ctx.isUpdate() && CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes());
        boolean inPlace = ctx.isUpdate() && !stub && !ctx.changes(TYPE, props).requiresReplacement();
        Integration integration;
        if (inPlace) {
            integration = update(resource, ctx, name, tags);
            putAttributes(resource, integration);
        } else {
            // The integration a replacement replaces is still there. One that keeps a name the template gives fails
            // as IntegrationAlreadyExistsFault, where a name the stack generated is a new one. One that keeps the
            // bucket and the target of an S3 event integration fails as IntegrationConflictOperationFault.
            integration = redshift.createIntegration(named(name) ? name : generatedName(ctx, resource.getLogicalId()),
                    sourceArn, targetArn, kmsKeyId, null, encryptionContext, tags, ctx.region());
            try {
                if (integration.isPollingEnabled()) {
                    zeroEtlConsumer.startPolling(integration);
                }
                putAttributes(resource, integration);
            } catch (RuntimeException failure) {
                // The resource does not name the new integration yet, so no rollback would delete it.
                try {
                    delete(TYPE, integration.getIntegrationArn(), ctx.region());
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        }
        resource.setPhysicalId(integration.getIntegrationArn());
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    /**
     * The name and the tags as they stand are snapshotted first, so a later resource's failure can put them back.
     * The rename goes first, being the one call that can refuse, so a refusal leaves the tags as they were.
     */
    private Integration update(StackResource resource, ProvisionContext ctx, String name, Map<String, String> tags) {
        String arn = ctx.priorPhysicalId();
        // An integration deleted outside the stack fails here with IntegrationNotFoundFault, as on AWS.
        Integration prior = redshift.describeIntegrations(arn, null, null, List.of()).integrations().getFirst();
        ObjectNode snapshot = snapshot(prior);
        if (named(name) && !name.equals(prior.getIntegrationName())) {
            redshift.modifyIntegration(arn, name, null);
        }
        resource.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        // Only the tags the previous template declared are the stack's to remove.
        Set<String> declared = ProvisionContext.resolveTags(ctx.priorProperties(), "Tags", ctx.priorEngine()).keySet();
        CfnRollback.reconcileTags(declared, tags, dropped -> redshift.deleteTags(arn, dropped),
                desired -> redshift.createTags(arn, desired));
        return redshift.describeIntegrations(arn, null, null, List.of()).integrations().getFirst();
    }

    private static boolean named(String name) {
        return name != null && !name.isBlank();
    }

    /** A name as AWS's resource handler makes one: the stack's generated name, lower case, with no run of hyphens. */
    private static String generatedName(ProvisionContext ctx, String logicalId) {
        return ctx.generatePhysicalName(logicalId, NAME_MAX_LENGTH, true).replaceAll("-{2,}", "-");
    }

    private static ObjectNode snapshot(Integration integration) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("name", integration.getIntegrationName());
        ObjectNode tags = snapshot.putObject("tags");
        integration.getTags().forEach(tags::put);
        return snapshot;
    }

    private static void putAttributes(StackResource resource, Integration integration) {
        // Formatted first, so a time that cannot be read leaves both attributes as they were.
        String createTime = createTime(integration.getCreateTime());
        resource.getAttributes().put("IntegrationArn", integration.getIntegrationArn());
        resource.getAttributes().put("CreateTime", createTime);
    }

    /**
     * The creation time as AWS's resource handler writes it, with {@code SimpleDateFormat}'s
     * {@code yyyy-MM-dd'T'HH:mm:ss.SSSSSSXXX} in UTC. Its fraction is the millisecond count padded to six
     * digits, not microseconds, so 49 ms reads {@code .000049}.
     */
    static String createTime(String stored) {
        Instant created = Instant.parse(stored);
        return CREATE_TIME_SECONDS.format(created)
                + String.format(Locale.ROOT, ".%06dZ", created.get(ChronoField.MILLI_OF_SECOND));
    }

    /** The poll stops for an integration that was already gone too, and runs on for one that could not be deleted. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("Redshift integration", physicalId, () -> redshift.deleteIntegration(physicalId),
                "IntegrationNotFoundFault");
        zeroEtlConsumer.stopPolling(physicalId);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /** A replacement is undone through the cleanup record, and an in-place update from the snapshot taken before it. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        String arn = resource.getPhysicalId();
        Integration restored = redshift.modifyIntegration(arn, CfnRollback.snapshotText(snapshot, "name"), null);
        // Every tag the integration has now is one to weigh, so the tags end as the snapshot holds them.
        CfnRollback.reconcileTags(redshift.listTagsForResource(arn).keySet(), JsonNodes.asTextMap(snapshot.path("tags")),
                dropped -> redshift.deleteTags(arn, dropped), kept -> redshift.createTags(arn, kept));
        putAttributes(resource, restored);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }
}
