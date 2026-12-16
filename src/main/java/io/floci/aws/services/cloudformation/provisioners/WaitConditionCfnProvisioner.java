package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.cloudformation.WaitConditionSignals;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Provisions {@code AWS::CloudFormation::WaitConditionHandle} and {@code AWS::CloudFormation::WaitCondition}.
 *
 * <p>A handle's physical id, and so its {@code Ref}, is the URL a signal is PUT to. AWS presigns an Amazon S3 URL;
 * Floci serves the URL itself, under the base URL a container it launches reaches it by, as a custom resource's
 * {@code ResponseURL} is, so the user data of an EC2 instance can signal it; see {@link WaitConditionSignals}.
 *
 * <p>A wait condition with a {@code Handle} holds the stack until the handle has {@code Count} success signals, a
 * failure signal, or {@code Timeout} seconds pass (User Guide, "Create wait conditions in a CloudFormation
 * template"). It fails with the reason AWS reports, and {@code Fn::GetAtt Data} is the JSON object of the counted
 * signals' UniqueId and Data. Its physical id, which is what {@code Ref} returns, is the handle's identity, the stack's
 * ARN and the handle's logical id, as AWS reports it.
 *
 * <p>A wait condition without a {@code Handle} is the form a {@code CreationPolicy} governs, which waits for
 * {@code SignalResource} calls. Floci has no SignalResource, so it completes at once, as it did before this
 * provisioner, and says so in its status reason.
 *
 * <p>An update that gives either resource a new physical id keeps the one it had, so a later resource's failure rolls
 * it back; see {@link #rollbackUpdate}.
 */
@ApplicationScoped
public class WaitConditionCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(WaitConditionCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SNAPSHOT_ATTR = CfnRollback.WAIT_CONDITION_UPDATE_SNAPSHOT_ATTR;

    public static final String HANDLE_TYPE = "AWS::CloudFormation::WaitConditionHandle";
    public static final String WAIT_CONDITION_TYPE = "AWS::CloudFormation::WaitCondition";

    /** The longest Timeout AWS accepts: "The maximum time that you can specify is 43200 seconds (12 hours)." */
    static final long MAX_TIMEOUT_SECONDS = 43_200;

    public static final String NO_SIGNALS_REASON = "Floci does not support SignalResource, so a wait condition without a"
            + " Handle completes without waiting for the signals its CreationPolicy asks for.";

    private final WaitConditionSignals signals;
    private final ContainerReachableEndpoint reachableEndpoint;
    private final ObjectMapper objectMapper;

    @Inject
    public WaitConditionCfnProvisioner(WaitConditionSignals signals, ContainerReachableEndpoint reachableEndpoint,
                                       ObjectMapper objectMapper) {
        this.signals = signals;
        this.reachableEndpoint = reachableEndpoint;
        this.objectMapper = objectMapper;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(HANDLE_TYPE, WAIT_CONDITION_TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        if (HANDLE_TYPE.equals(resource.getResourceType())) {
            provisionHandle(resource, ctx);
        } else {
            provisionWaitCondition(resource, properties, ctx);
        }
    }

    // A handle has no properties, so an update leaves it as it is: "Updates aren't supported for this resource." One
    // whose id is no handle URL, the stub an older Floci gave it, gets one.
    private void provisionHandle(StackResource resource, ProvisionContext ctx) {
        if (WaitConditionSignals.tokenOf(resource.getPhysicalId()).isEmpty()) {
            if (ctx.isUpdate()) {
                snapshotBeforeUpdate(resource);
            }
            String token = signals.createHandle(ctx.accountId(), stackArn(ctx) + "/" + resource.getLogicalId());
            resource.setPhysicalId(reachableEndpoint.customResourceResponseBaseUrl() + WaitConditionSignals.PATH + token);
        }
        resource.getAttributes().put("Id", resource.getPhysicalId());
    }

    private void provisionWaitCondition(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        String handleUrl = blankToNull(ctx.resolveOptional(properties, "Handle"));
        if (handleUrl == null) {
            if (!AwsArnUtils.isArn(resource.getPhysicalId())) {
                if (ctx.isUpdate()) {
                    snapshotBeforeUpdate(resource);
                }
                resource.setPhysicalId(stackArn(ctx) + "/" + resource.getLogicalId());
            }
            resource.getAttributes().put("Id", resource.getPhysicalId());
            resource.setStatusReason(NO_SIGNALS_REASON);
            return;
        }
        // Each property reads "Updates aren't supported": an update waits again only on a new handle, which is
        // what AWS asks for each time a resource with a wait condition is updated (WaitConditionHandle, Template
        // Reference), and keeps the Data of the signals that completed it otherwise.
        if (ctx.isUpdate() && handleUrl.equals(priorHandle(ctx))) {
            return;
        }
        int count = count(properties, ctx);
        Duration timeout = timeout(properties, ctx);
        Optional<String> token = WaitConditionSignals.tokenOf(handleUrl);
        String physicalId = token.flatMap(signals::handleId).orElseGet(() -> stackArn(ctx) + "/" + resource.getLogicalId());
        WaitConditionSignals.Outcome outcome = signals.await(token.orElse(null), count, timeout,
                Objects.requireNonNullElse(ctx.engine().stackId(), ""));
        if (outcome.result() != WaitConditionSignals.Outcome.Result.SUCCESS) {
            LOG.infov("Wait condition {0} in stack {1} failed: {2}", resource.getLogicalId(), ctx.stackName(),
                    outcome.reason());
            throw new AwsException("WaitConditionFailed", outcome.reason(), 400);
        }
        if (ctx.isUpdate()) {
            snapshotBeforeUpdate(resource);
        }
        resource.setPhysicalId(physicalId);
        resource.getAttributes().put("Id", physicalId);
        try {
            resource.getAttributes().put("Data", objectMapper.writeValueAsString(outcome.data()));
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not write the signal data of " + resource.getLogicalId(), e);
        }
    }

    // The physical id and the attributes this provisioner sets, as the resource had them before the update changes them.
    private static void snapshotBeforeUpdate(StackResource resource) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("physicalId", resource.getPhysicalId());
        snapshot.put("Id", resource.getAttributes().get("Id"));
        snapshot.put("Data", resource.getAttributes().get("Data"));
        resource.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
    }

    private static String priorHandle(ProvisionContext ctx) {
        JsonNode prior = ctx.priorProperties();
        if (prior == null || !prior.has("Handle")) {
            return null;
        }
        return blankToNull(ctx.priorEngine().resolve(prior.get("Handle")));
    }

    // "If not specified, the default value is 1."
    private static int count(JsonNode properties, ProvisionContext ctx) {
        Integer count = ctx.resolveOptionalInt(properties, "Count");
        if (count == null) {
            return 1;
        }
        if (count < 1) {
            throw new AwsException("ValidationError", "Count must be at least 1.", 400);
        }
        return count;
    }

    // A whole number of seconds, written as a string or a number, up to 12 hours.
    private static Duration timeout(JsonNode properties, ProvisionContext ctx) {
        String value = blankToNull(ctx.resolveOptional(properties, "Timeout"));
        long seconds;
        try {
            seconds = value == null ? -1 : Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            seconds = -1;
        }
        if (seconds < 0 || seconds > MAX_TIMEOUT_SECONDS) {
            throw new AwsException("ValidationError",
                    "Timeout must be a number of seconds from 0 to " + MAX_TIMEOUT_SECONDS + ".", 400);
        }
        return Duration.ofSeconds(seconds);
    }

    private static String stackArn(ProvisionContext ctx) {
        String stackId = ctx.engine().stackId();
        if (AwsArnUtils.isArn(stackId)) {
            return stackId;
        }
        return AwsArnUtils.Arn.of("cloudformation", ctx.region(), ctx.accountId(),
                "stack/" + Objects.requireNonNullElse(ctx.stackName(), "") + "/" + UUID.randomUUID()).toString();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    @Override
    public void delete(StackResource resource, String region) {
        if (HANDLE_TYPE.equals(resource.getResourceType())) {
            WaitConditionSignals.tokenOf(resource.getPhysicalId()).ifPresent(signals::removeHandle);
        }
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
    }

    /**
     * Puts back the physical id, {@code Id} and {@code Data} the snapshot holds: a wait condition the update moved to
     * a new handle names the old one again, with the data of the signals that completed it, and a handle the update
     * gave a URL in place of an older Floci's stub id gets the stub id back and its new handle is forgotten. Without a
     * snapshot the update changed neither, so there is nothing to undo.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return true;
        }
        if (HANDLE_TYPE.equals(resource.getResourceType())) {
            WaitConditionSignals.tokenOf(resource.getPhysicalId()).ifPresent(signals::removeHandle);
        }
        resource.setPhysicalId(CfnRollback.snapshotText(snapshot, "physicalId"));
        for (String attribute : List.of("Id", "Data")) {
            String value = CfnRollback.snapshotText(snapshot, attribute);
            if (value == null) {
                resource.getAttributes().remove(attribute);
            } else {
                resource.getAttributes().put(attribute, value);
            }
        }
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }
}
