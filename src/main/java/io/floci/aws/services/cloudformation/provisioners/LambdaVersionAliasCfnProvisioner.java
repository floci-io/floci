package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.ProvisionedAllocationRetiringException;
import io.floci.aws.services.lambda.ProvisionedConcurrencyPool;
import io.floci.aws.services.lambda.model.LambdaAlias;
import io.floci.aws.services.lambda.model.LambdaFunction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * CloudFormation provisioning for {@code AWS::Lambda::Version} and {@code AWS::Lambda::Alias}.
 *
 * <p>Covers only these two types, not {@code AWS::Lambda::Function}, which
 * {@code LambdaCfnProvisioner} owns. The
 * two types are what SAM's {@code AutoPublishAlias} expands into, and without them an
 * alias-qualified invoke ({@code <function>:production}) fails with "Alias not found" even though
 * the template declared the alias and the stack reported CREATE_COMPLETE.
 *
 * <p>The Lambda service already implements both operations, so this is plumbing rather than new
 * service behavior.
 */
@ApplicationScoped
public class LambdaVersionAliasCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(LambdaVersionAliasCfnProvisioner.class);

    private static final Duration PROVISIONED_RETIREMENT_WAIT = Duration.ofSeconds(30);
    private static final Duration PROVISIONED_POLL = Duration.ofMillis(200);
    /** Long enough for a first image pull and a slow runtime initialization. */
    private static final Duration PROVISIONED_READY_WAIT = Duration.ofMinutes(10);

    private final LambdaService lambdaService;
    private final Duration readyWait;
    private final Duration poll;

    @Inject
    public LambdaVersionAliasCfnProvisioner(LambdaService lambdaService) {
        this(lambdaService, PROVISIONED_READY_WAIT, PROVISIONED_POLL);
    }

    LambdaVersionAliasCfnProvisioner(LambdaService lambdaService, Duration readyWait, Duration poll) {
        this.lambdaService = lambdaService;
        this.readyWait = readyWait;
        this.poll = poll;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::Lambda::Version", "AWS::Lambda::Alias");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case "AWS::Lambda::Version" -> provisionVersion(r, props, ctx);
            case "AWS::Lambda::Alias" -> provisionAlias(r, props, ctx);
            default -> throw new IllegalStateException(
                    "LambdaVersionAliasCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if ("AWS::Lambda::Version".equals(resourceType)) {
            deleteVersion(physicalId, region);
            return;
        }
        if (!"AWS::Lambda::Alias".equals(resourceType)) {
            return;
        }
        // The physical id is the alias ARN (arn:…:function:<name>:<alias>), so the function name
        // and alias name come back out of it.
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolve(physicalId);
        if (ref.qualifier() == null) {
            LOG.debugv("Not an alias ARN, nothing to delete: {0}", physicalId);
            return;
        }
        try {
            lambdaService.deleteAlias(region, ref.name(), ref.qualifier());
        } catch (AwsException e) {
            // Already gone (function deleted first, or a partial rollback) — deleting a stack
            // must stay idempotent.
            LOG.debugv("Alias {0} already absent: {1}", physicalId, e.getMessage());
        }
    }

    private void deleteVersion(String physicalId, String region) {
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolveWithRegion(region, physicalId, null);
        String version = ref.qualifier();
        if (version == null || !version.chars().allMatch(value -> value >= '0' && value <= '9')) {
            // Older stacks can carry a generic placeholder. Never turn that into a whole-function delete.
            LOG.debugv("Not a published version ARN, nothing to delete: {0}", physicalId);
            return;
        }
        CfnDeletes.safeDelete("Lambda version", physicalId,
                () -> lambdaService.deleteFunction(region, physicalId, version), "ResourceNotFoundException");
    }

    private void provisionVersion(StackResource r, JsonNode props, ProvisionContext ctx) {
        String functionName = ctx.resolveOptional(props, "FunctionName");
        if (functionName == null || functionName.isBlank()) {
            throw new IllegalArgumentException(
                    "AWS::Lambda::Version requires FunctionName (" + r.getLogicalId() + ")");
        }
        String description = ctx.resolveOptional(props, "Description");

        // Version resources are immutable in CloudFormation. An update re-invokes provision with
        // the prior physical id, and publishing again would mint a new version and repoint every
        // Ref to it, so the version this resource already published is kept while it still exists.
        String previous = r.getPhysicalId();
        if (previous != null && existingVersionIsCurrent(ctx.region(), functionName, previous)) {
            r.getAttributes().put("Version", previous.substring(previous.lastIndexOf(':') + 1));
            r.getAttributes().put("FunctionArn", previous);
            return;
        }

        LambdaFunction version = lambdaService.publishVersion(ctx.region(), functionName, description);

        // Matches real CloudFormation: Ref returns the qualified ARN, GetAtt Version the version
        // number (what the Alias resource references), GetAtt FunctionArn the qualified ARN.
        r.setPhysicalId(version.getFunctionArn());
        r.getAttributes().put("Version", version.getVersion());
        r.getAttributes().put("FunctionArn", version.getFunctionArn());
    }

    /** True when {@code physicalId} names a still-published version of the function in the template. */
    private boolean existingVersionIsCurrent(String region, String functionName, String physicalId) {
        int sep = physicalId.lastIndexOf(':');
        if (sep <= 0) {
            return false;
        }
        String version = physicalId.substring(sep + 1);
        String baseArn = physicalId.substring(0, sep);
        try {
            LambdaFunction fn = lambdaService.getFunction(region, functionName);
            if (!baseArn.equals(fn.getFunctionArn().replace(":$LATEST", ""))) {
                return false; // the FunctionName property now points at a different function
            }
            return lambdaService.listVersionsByFunction(region, functionName).stream()
                    .anyMatch(v -> version.equals(v.getVersion()));
        } catch (AwsException e) {
            return false;
        }
    }

    private void provisionAlias(StackResource r, JsonNode props, ProvisionContext ctx) {
        String functionName = ctx.resolveOptional(props, "FunctionName");
        String aliasName = ctx.resolveOptional(props, "Name");
        if (functionName == null || functionName.isBlank() || aliasName == null || aliasName.isBlank()) {
            throw new IllegalArgumentException(
                    "AWS::Lambda::Alias requires FunctionName and Name (" + r.getLogicalId() + ")");
        }
        String functionVersion = ctx.resolveOptional(props, "FunctionVersion");
        String description = ctx.resolveOptional(props, "Description");

        Map<String, Double> routingConfig = parseRoutingConfig(props, ctx);
        Integer provisionedExecutions = provisionedExecutions(r, props, ctx);
        if (provisionedExecutions == null
                && ctx.changes(r.getResourceType(), props).dropped().contains("ProvisionedConcurrencyConfig")) {
            // Before the alias moves: the allocation being dropped could otherwise refuse the new target.
            CfnDeletes.safeDelete("Lambda alias provisioned concurrency", aliasName,
                    () -> lambdaService.deleteProvisionedConcurrency(ctx.region(), functionName, aliasName),
                    "ResourceNotFoundException");
        }

        LambdaAlias alias;
        boolean created = false;
        try {
            alias = lambdaService.createAlias(ctx.region(), functionName, aliasName,
                    functionVersion, description, routingConfig);
            created = true;
        } catch (AwsException e) {
            // An alias surviving from a prior deploy makes create conflict; converge on it rather
            // than failing the stack, so a redeploy is idempotent.
            if (!"ResourceConflictException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Alias {0} exists on {1}, updating instead", aliasName, functionName);
            // An absent RoutingConfig clears any previous weights, since an empty map clears in
            // LambdaService#updateAlias while null keeps what is there.
            alias = lambdaService.updateAlias(ctx.region(), functionName, aliasName,
                    functionVersion, description, routingConfig != null ? routingConfig : Map.of());
            if (description == null && ctx.changes(r.getResourceType(), props).dropped().contains("Description")) {
                alias = lambdaService.replaceAliasDescription(ctx.region(), functionName, aliasName, null);
            }
        }

        if (provisionedExecutions != null) {
            try {
                // An allocation follows its alias to a new version by itself, so an update that leaves
                // the configuration as it was does not put it again. It does not follow a rename, which
                // creates a new alias. Either way the alias completes only once its capacity is ready.
                if (created || !ctx.isUpdate()
                        || ctx.changes(r.getResourceType(), props).kindOf("ProvisionedConcurrencyConfig")
                                != PropertyChanges.Kind.UNCHANGED) {
                    putProvisionedConcurrency(ctx.region(), functionName, aliasName, provisionedExecutions);
                }
                awaitProvisionedConcurrency(ctx.region(), functionName, aliasName);
            } catch (RuntimeException e) {
                // A failed resource is not deleted on rollback, and the alias this call just created
                // would keep its version from being deleted.
                if (created) {
                    deleteCreatedAlias(ctx.region(), functionName, aliasName, e);
                }
                throw e;
            }
        }

        r.setPhysicalId(alias.getAliasArn());
        r.getAttributes().put("AliasArn", alias.getAliasArn());
    }

    /**
     * Retries while the pool is still stopping the environments of the version the alias left, which
     * it refuses with {@link ProvisionedAllocationRetiringException} until they are gone.
     */
    private void putProvisionedConcurrency(String region, String functionName, String aliasName, int executions) {
        long deadline = System.nanoTime() + PROVISIONED_RETIREMENT_WAIT.toNanos();
        while (true) {
            try {
                lambdaService.putProvisionedConcurrency(region, functionName, aliasName, executions);
                return;
            } catch (ProvisionedAllocationRetiringException e) {
                if (System.nanoTime() > deadline) {
                    throw e;
                }
            }
            pause(functionName, aliasName);
        }
    }

    /**
     * Waits for the allocation to reach {@code READY}, as CloudFormation does, and fails the resource
     * with the initialization error when it turns {@code FAILED}.
     */
    private void awaitProvisionedConcurrency(String region, String functionName, String aliasName) {
        long deadline = System.nanoTime() + readyWait.toNanos();
        while (true) {
            ProvisionedConcurrencyPool.Status status =
                    lambdaService.getProvisionedConcurrency(region, functionName, aliasName);
            String state = status == null ? null : status.status();
            if ("READY".equals(state)) {
                return;
            }
            if ("FAILED".equals(state)) {
                throw new IllegalStateException("Provisioned concurrency for " + functionName + ":" + aliasName
                        + " failed: " + (status.reason() != null ? status.reason() : "initialization failed"));
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("Provisioned concurrency for " + functionName + ":" + aliasName
                        + " did not become READY within " + readyWait.toSeconds() + " seconds");
            }
            pause(functionName, aliasName);
        }
    }

    private void pause(String functionName, String aliasName) {
        try {
            Thread.sleep(poll.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the provisioned concurrency of "
                    + functionName + ":" + aliasName, e);
        }
    }

    private void deleteCreatedAlias(String region, String functionName, String aliasName, RuntimeException cause) {
        try {
            lambdaService.deleteAlias(region, functionName, aliasName);
        } catch (RuntimeException cleanup) {
            LOG.warnv(cleanup, "Could not delete alias {0} of {1} after its provisioned concurrency failed",
                    aliasName, functionName);
            cause.addSuppressed(cleanup);
        }
    }

    /**
     * The declared {@code ProvisionedConcurrencyConfig.ProvisionedConcurrentExecutions}, or null when
     * the template does not declare the property, validated before the alias is written.
     */
    private Integer provisionedExecutions(StackResource r, JsonNode props, ProvisionContext ctx) {
        JsonNode config = props == null || !props.has("ProvisionedConcurrencyConfig") ? null
                : ctx.engine().resolvePropertyShape(props.get("ProvisionedConcurrencyConfig"));
        if (config == null || config.isMissingNode() || config.isNull()) {
            return null;
        }
        Integer executions = config.isObject() ? ctx.resolveOptionalInt(config, "ProvisionedConcurrentExecutions") : null;
        if (executions == null) {
            throw new IllegalArgumentException("ProvisionedConcurrencyConfig requires "
                    + "ProvisionedConcurrentExecutions (" + r.getLogicalId() + ")");
        }
        return executions;
    }

    /**
     * Parses the CloudFormation {@code RoutingConfig.AdditionalVersionWeights} list
     * ({@code [{FunctionVersion, FunctionWeight}]}) into the service's version-to-weight map.
     */
    private Map<String, Double> parseRoutingConfig(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("RoutingConfig") || props.get("RoutingConfig").isNull()) {
            return null;
        }
        Map<String, Double> routing = new LinkedHashMap<>();
        JsonNode weights = props.get("RoutingConfig").path("AdditionalVersionWeights");
        if (weights.isArray()) {
            for (JsonNode weight : weights) {
                String version = ctx.engine().resolve(weight.get("FunctionVersion"));
                routing.put(version, Double.parseDouble(ctx.engine().resolve(weight.get("FunctionWeight"))));
            }
        }
        return routing;
    }
}
