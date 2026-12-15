package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.metrics.ResourceMetricsConfigurationService;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration.ResourceMetricSelection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions {@code AWS::CloudWatch::ResourceMetricsConfiguration}, which "Turns on CloudWatch detailed monitoring for
 * an individual AWS resource." "The resource is identified by its Amazon Resource Name (ARN), and the ARN also serves
 * as the identifier for this CloudFormation resource", so {@code Ref} is the monitored resource's ARN, and
 * {@code CreatedAt} and {@code UpdatedAt} are the configuration's timestamps.
 *
 * <p>{@code MetricSelections} updates in place and replaces the selections, so a dropped list collects "all available
 * detailed metrics". {@code ResourceArn} requires replacement: the new ARN's configuration is created, and the old one
 * is deleted once the update commits. A create for an ARN that has a configuration fails as a resource handler fails a
 * create of a resource that exists, and {@code CreatedAt} or {@code UpdatedAt} set in the template is refused, as
 * read-only properties "can't be set by the user". A failed update puts the previous selections back. A
 * configuration already gone with its replication group is taken as deleted.
 */
@ApplicationScoped
public class CloudWatchResourceMetricsConfigurationCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::CloudWatch::ResourceMetricsConfiguration";
    private static final String SNAPSHOT = CfnRollback.RESOURCE_METRICS_CONFIGURATION_UPDATE_SNAPSHOT_ATTR;
    private static final List<String> READ_ONLY = List.of("CreatedAt", "UpdatedAt");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final ResourceMetricsConfigurationService configurations;

    @Inject
    public CloudWatchResourceMetricsConfigurationCfnProvisioner(ResourceMetricsConfigurationService configurations) {
        this.configurations = configurations;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        resource.getAttributes().remove(SNAPSHOT);
        Map<String, String> attributesBefore = Map.copyOf(resource.getAttributes());
        JsonNode resolved = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        CfnExceptions.refuseReadOnly(resolved, READ_ONLY);
        String arn = JsonNodes.asText(resolved.path("ResourceArn"));
        List<ResourceMetricSelection> selections = selections(resolved);
        String region = ctx.region();
        ResourceMetricsConfiguration configuration;
        // Only the configured ARN updates in place. Any other prior id, a replaced ARN or a dispatcher stub from
        // before this provisioner existed, means a new configuration.
        if (ctx.isUpdate() && arn.equals(ctx.priorPhysicalId())) {
            configuration = configurations.get(region, arn);
            PropertyChanges changes = ctx.changes(TYPE, props);
            // A selection whose Ref reads a resource this update replaces is UNCHANGED in the template, yet resolves
            // to a new value, so the resolved selections are compared with the stored ones as well.
            if (!changes.added().isEmpty() || !changes.changed().isEmpty() || !changes.dropped().isEmpty()
                    || !Objects.equals(configuration.metricSelections(), selections)) {
                ResourceMetricsConfiguration prior = configuration;
                configuration = configurations.update(region, arn, selections);
                resource.getAttributes().put(SNAPSHOT, MAPPER.createObjectNode().put("region", region)
                        .set("configuration", MAPPER.valueToTree(prior)).toString());
            }
        } else {
            configuration = create(region, arn, selections);
        }
        resource.setPhysicalId(arn);
        putTimestamps(resource, configuration);
        ReplacementCleanup.record(resource, ctx, attributesBefore);
    }

    private static void putTimestamps(StackResource resource, ResourceMetricsConfiguration configuration) {
        resource.getAttributes().put("CreatedAt", timestamp(configuration.createdAt()));
        resource.getAttributes().put("UpdatedAt", timestamp(configuration.updatedAt()));
    }

    private ResourceMetricsConfiguration create(String region, String arn, List<ResourceMetricSelection> selections) {
        try {
            return configurations.create(region, arn, selections);
        } catch (AwsException refused) {
            if ("ConflictException".equals(refused.getErrorCode())) {
                throw CfnExceptions.alreadyExists(TYPE, arn);
            }
            throw refused;
        }
    }

    /** {@code instant} to the millisecond, as the API answers it. */
    private static String timestamp(Instant instant) {
        return instant.truncatedTo(ChronoUnit.MILLIS).toString();
    }

    /** The selections the template lists, the model having checked each; null when it lists none. */
    private static List<ResourceMetricSelection> selections(JsonNode resolved) {
        JsonNode list = resolved.path("MetricSelections");
        if (list.isMissingNode() || list.isNull()) {
            return null;
        }
        List<ResourceMetricSelection> selections = new ArrayList<>();
        for (JsonNode selection : list) {
            List<String> names = new ArrayList<>();
            for (JsonNode name : selection.path("IncludeMetrics")) {
                names.add(JsonNodes.asText(name));
            }
            selections.add(new ResourceMetricSelection(names));
        }
        return selections;
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    /** Deletes the configuration a replacement displaced; an in-place update has only its snapshot to spend. */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        UpdateCleanupResult replaced = ReplacementCleanup.complete(resource, this::delete);
        if (!replaced.applicable() && resource.getAttributes().containsKey(SNAPSHOT)) {
            return new UpdateCleanupResult(true, true, null, 0, null);
        }
        return replaced;
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
        resource.getAttributes().remove(SNAPSHOT);
    }

    /**
     * A replacement deletes the configuration it created; an in-place update puts the selections it replaced back, the
     * attributes taking the timestamps of that write, and one that wrote nothing has nothing to undo.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot == null) {
            return true;
        }
        ResourceMetricsConfiguration prior = MAPPER.convertValue(snapshot.path("configuration"),
                ResourceMetricsConfiguration.class);
        putTimestamps(resource, configurations.update(JsonNodes.asText(snapshot.path("region")),
                prior.resourceArn(), prior.metricSelections()));
        resource.getAttributes().remove(SNAPSHOT);
        return true;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (!AwsArnUtils.isArn(physicalId)) {
            return;
        }
        CfnDeletes.safeDelete("CloudWatch resource metrics configuration", physicalId,
                () -> configurations.delete(region, physicalId), "ResourceNotFoundException");
    }
}
