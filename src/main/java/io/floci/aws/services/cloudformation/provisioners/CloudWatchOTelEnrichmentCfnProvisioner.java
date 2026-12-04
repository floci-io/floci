package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.metrics.OTelEnrichmentService;
import io.floci.aws.services.cloudwatch.metrics.model.OTelEnrichment;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamFilter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Provisions {@code AWS::CloudWatch::OTelEnrichment}, "a singleton resource": "only one OTelEnrichment resource can
 * exist per AWS account. Creating the resource starts enrichment, and deleting it stops enrichment." The
 * filters change "without interrupting enrichment. CloudFormation applies the change by calling
 * UpdateOTelEnrichment", which replaces both lists as a pair, so a list an update drops is cleared. The resource has no
 * tag setting, so enrichment starts with resource tag enrichment, its default, and "Before creating this resource, you
 * must enable resource tags on telemetry for your account."
 *
 * <p>{@code Ref} and {@code AccountId} are the account, and {@code Status} is {@code RUNNING}, the resource schema
 * spelling the API's {@code Running} in upper case. A create while enrichment already runs fails as CloudFormation's
 * handlers fail a create of a resource that exists. An in-place update keeps the filters it replaced, and a stack
 * rollback puts them back as {@code UpdateOTelEnrichment} replaces them, as CloudFormation rolls back by updating to
 * the previous properties, without refusing filters a rule added since they were written would refuse.
 */
@ApplicationScoped
public class CloudWatchOTelEnrichmentCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::CloudWatch::OTelEnrichment";
    private static final String SNAPSHOT = CfnRollback.OTEL_ENRICHMENT_UPDATE_SNAPSHOT_ATTR;
    private static final String RUNNING = "RUNNING";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final OTelEnrichmentService enrichments;

    @Inject
    public CloudWatchOTelEnrichmentCfnProvisioner(OTelEnrichmentService enrichments) {
        this.enrichments = enrichments;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        if (resource.getAttributes().containsKey(SNAPSHOT)) {
            throw new AwsException("ResourceConflictException", "OTel enrichment update cleanup is still pending",
                    400);
        }
        JsonNode resolved = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        List<MetricStreamFilter> include = selectors(resolved, "IncludeFilters");
        List<MetricStreamFilter> exclude = selectors(resolved, "ExcludeFilters");
        String region = ctx.region();
        if (ctx.isUpdate()) {
            PropertyChanges changes = ctx.changes(TYPE, props);
            OTelEnrichment running = enrichments.get(region).orElse(null);
            // A filter whose Ref reads a resource this update replaces is UNCHANGED in the template, yet resolves to
            // a new value, so the resolved filters are compared with the running ones as well.
            boolean updates = !changes.added().isEmpty() || !changes.changed().isEmpty()
                    || !changes.dropped().isEmpty() || !applies(running, include, exclude);
            String snapshot = snapshot(region, updates ? running : null);
            if (updates) {
                enrichments.update(region, include, exclude, null);
            }
            resource.getAttributes().put(SNAPSHOT, snapshot);
        } else if (enrichments.startIfStopped(region, include, exclude, null).isEmpty()) {
            throw CfnExceptions.alreadyExists(TYPE, ctx.accountId());
        }
        resource.setPhysicalId(ctx.accountId());
        resource.getAttributes().put("AccountId", ctx.accountId());
        resource.getAttributes().put("Status", RUNNING);
    }

    /**
     * The selectors of the list {@code property}, the model having checked each against the schema; a list the
     * template leaves out is empty. The schema's {@code uniqueItems} refuses a selector given twice.
     */
    private static List<MetricStreamFilter> selectors(JsonNode resolved, String property) {
        JsonNode list = resolved.path(property);
        List<MetricStreamFilter> selectors = new ArrayList<>();
        Set<JsonNode> seen = new HashSet<>();
        for (int i = 0; i < list.size(); i++) {
            JsonNode selector = list.get(i);
            if (!seen.add(selector)) {
                throw CfnPropertyTypes.modelValidation("#/" + property + ": array items are not unique)");
            }
            List<String> names = new ArrayList<>();
            JsonNode metricNames = selector.path("MetricNames");
            for (JsonNode name : metricNames) {
                names.add(JsonNodes.asText(name));
            }
            if (Set.copyOf(names).size() != names.size()) {
                throw CfnPropertyTypes.modelValidation("#/" + property + "/" + i + "/MetricNames: array items are"
                        + " not unique)");
            }
            selectors.add(new MetricStreamFilter(JsonNodes.asText(selector.path("Namespace")), names));
        }
        return selectors;
    }

    /** Whether {@code running} applies exactly {@code include} and {@code exclude}, each in its order. */
    private static boolean applies(OTelEnrichment running, List<MetricStreamFilter> include,
                                   List<MetricStreamFilter> exclude) {
        return running != null && comparable(running.includeFilters()).equals(comparable(include))
                && comparable(running.excludeFilters()).equals(comparable(exclude));
    }

    /** Each selector as its namespace and metric names, the filter type having no equality of its own. */
    private static List<List<Object>> comparable(List<MetricStreamFilter> filters) {
        return filters == null ? List.of() : filters.stream()
                .map(filter -> Arrays.<Object>asList(filter.getNamespace(), filter.getMetricNames()))
                .toList();
    }

    /** The update's region and the enrichment it replaced, none when it changed nothing. */
    private static String snapshot(String region, OTelEnrichment prior) {
        return MAPPER.createObjectNode().put("region", region).set("enrichment", MAPPER.valueToTree(prior))
                .toString();
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        enrichments.stop(region);
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(SNAPSHOT);
    }

    /**
     * Puts back the filters the failed update replaced, without the checks a new request gets, as they were accepted
     * when written; an update that changed nothing has nothing to undo.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        String raw = resource.getAttributes().get(SNAPSHOT);
        if (raw == null) {
            return false;
        }
        try {
            JsonNode snapshot = MAPPER.readTree(raw);
            JsonNode prior = snapshot.path("enrichment");
            if (prior.isObject()) {
                OTelEnrichment previous = MAPPER.treeToValue(prior, OTelEnrichment.class);
                enrichments.restore(JsonNodes.asText(snapshot.path("region")), previous.includeFilters(),
                        previous.excludeFilters());
            }
        } catch (JacksonException error) {
            throw new IllegalStateException("Cannot read OTel enrichment rollback state", error);
        }
        resource.getAttributes().remove(SNAPSHOT);
        return true;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        if (resource.getAttributes().containsKey(SNAPSHOT)) {
            return new UpdateCleanupResult(true, true, null, 0, null);
        }
        return UpdateCleanupResult.notApplicable();
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
    }
}
