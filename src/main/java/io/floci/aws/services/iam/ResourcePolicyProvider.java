package io.floci.aws.services.iam;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Supplies the resource-based policy documents that apply to a given (credentialScope, resourceArn).
 *
 * <p>Implemented by services that support resource-based policies (such as S3 for bucket policies);
 * consumed lazily by {@code IamEnforcementFilter} via {@code Instance<ResourcePolicyProvider>}
 * so IAM never depends on resource-owning services directly.</p>
 */
public interface ResourcePolicyProvider {

    record ResourcePolicy(String policyDocument, String ownerAccountId) {}

    /**
     * Parses a regional, account-owned ARN for the service. Resource-name constraints remain
     * with the provider, since a queue, topic and event bus have different name shapes.
     */
    static Optional<AwsArnUtils.Arn> regionalArn(String resourceArn, String service) {
        if (!AwsArnUtils.isArnFor(resourceArn, service)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        if (arn.region().isBlank() || !AccountResolver.isAccountId(arn.accountId())) {
            return Optional.empty();
        }
        return Optional.of(arn);
    }

    /**
     * The policy with {@code resourceArn} as the {@code Resource} of each statement that names none. A resource
     * policy is attached to its one resource, and AWS's own examples leave {@code Resource} out (a Redshift
     * Serverless {@code PutResourcePolicy}'s; a CodeArtifact repository policy's, "Because the resource is
     * implied"), which the evaluator would read as a statement that matches nothing. The document as it is when it
     * is no JSON the mapper reads, which a policy stored as a JSON object is not expected to be.
     */
    static String withResource(ObjectMapper objectMapper, String document, String resourceArn) {
        try {
            JsonNode root = objectMapper.readTree(document);
            JsonNode statements = root.path("Statement");
            boolean changed = false;
            for (JsonNode statement : statements.isArray() ? statements : List.of(statements)) {
                if (statement instanceof ObjectNode object && !object.has("Resource") && !object.has("NotResource")) {
                    object.put("Resource", resourceArn);
                    changed = true;
                }
            }
            return changed ? objectMapper.writeValueAsString(root) : document;
        } catch (JacksonException e) {
            return document;
        }
    }

    /**
     * What a provider supplies for a resource whose policy is attached to it: {@code document}, with the resource as
     * the {@code Resource} of each statement that names none ({@link #withResource}), owned by the account the ARN
     * names. A resource with no policy ({@code document} null or blank) is still that account's, with no document:
     * a request of another account on it is decided across accounts, where its absent policy grants nothing, as one on
     * a resource whose policy grants it nothing is. Nothing for an ARN naming no account.
     */
    static List<ResourcePolicy> attached(ObjectMapper objectMapper, String resourceArn, String document) {
        String owner = AwsArnUtils.parse(resourceArn).accountId();
        if (document == null || document.isBlank()) {
            return AccountResolver.isAccountId(owner) ? List.of(new ResourcePolicy(null, owner)) : List.of();
        }
        return List.of(new ResourcePolicy(withResource(objectMapper, document, resourceArn), owner));
    }

    /**
     * Returns the resource-based policies that apply to the specified resource,
     * or an empty list if none apply.
     *
     * @param credentialScope the signing credential scope, e.g. "s3"
     * @param resourceArn the target resource ARN, e.g. "arn:aws:s3:::my-bucket/key"
     * @return policy documents and owning account applying to the resource, or an empty list
     */
    List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn);

    /**
     * Policies applying to an action. A service may exclude operations that do not act on
     * an existing resource.
     */
    default List<ResourcePolicy> getResourcePolicies(String credentialScope, String action, String resourceArn) {
        return getResourcePolicies(credentialScope, resourceArn);
    }

    /**
     * The ARN the resource is actually named by, which policies are matched against. A request's
     * resource ARN is built in the request's partition; a provider whose resources outlive that
     * (an S3 bucket reachable from any partition) returns it in the partition the resource lives
     * in. The default is the ARN unchanged.
     *
     * @param credentialScope the signing credential scope, e.g. "s3"
     * @param resourceArn the resource ARN built from the request
     * @return the resource ARN policies should see
     */
    default String resolveResourceArn(String credentialScope, String resourceArn) {
        return resourceArn;
    }

    /**
     * As {@link #resolveResourceArn(String, String)}, for a request checked as {@code action}: a provider whose service
     * reaches a resource another account holds by the name a request gives for some actions alone returns it as that
     * account's for those (an AMP workspace, which a caller the workspace's policy names reaches by its id for the
     * actions that policy gives). The default is the two-argument resolution.
     *
     * @param action the action being checked, e.g. "aps:QueryMetrics"; null when none is
     */
    default String resolveResourceArn(String credentialScope, String action, String resourceArn) {
        return resolveResourceArn(credentialScope, resourceArn);
    }

    /**
     * The Region the resource lives in, as this service keeps it, for a resource whose ARN names none (an S3
     * bucket's). The default is null, a service that does not know it.
     *
     * @param credentialScope the signing credential scope, e.g. "s3"
     * @param resourceArn the resource ARN built from the request
     * @return the resource's Region, or null
     */
    default String resourceRegion(String credentialScope, String resourceArn) {
        return null;
    }

    /**
     * The principals the grants this service keeps let make the request for {@code action} on
     * {@code resourceArn}, as the service decides a grant applies to the request: {@code context} holds
     * the request's condition keys, and {@code request} reads its JSON body, null when it is not known. The
     * body is read only when a service asks for it, so a request no grant is decided by, such as an S3
     * upload, is never buffered for it. None by default, for a service that keeps no grants.
     *
     * @param resourceArn the resource the request is decided on, or {@code *} when it names none
     * @param action      the action the request is decided for, e.g. "kms:Decrypt"
     * @param context     the request's condition keys
     * @param request     reads the request's JSON body, which may be null; or null itself
     * @return the grantee principals, as each grant names it
     */
    default List<String> grantees(String resourceArn, String action, Map<String, List<String>> context,
                                  Supplier<JsonNode> request) {
        return List.of();
    }

    /**
     * Told that the grants allowed a caller of {@code account} the request for {@code action} on
     * {@code resourceArn}, which the resource's policies alone did not allow, so the request rests on them. Nothing
     * by default, for a service that keeps no grant whose answer can change before the request acts.
     *
     * @param resourceArn the resource the request is decided on
     * @param action      the action the request is decided for
     * @param account     the account of the caller
     */
    default void decidedByGrants(String resourceArn, String action, String account) {
    }

    /**
     * Whether a setting this service keeps on {@code resourceArn} refuses {@code action} to an IAM principal of
     * {@code account} outright, as an explicit Deny in the resource's policy does, whatever its policies and grants
     * allow: S3's {@code RestrictPublicBuckets} on a bucket whose policy is public, which "blocks all cross-account
     * access" to it, and any denial from which "is explicit". An AWS service principal's call is decided apart and
     * never reaches this. False by default, for a service that keeps no such setting.
     *
     * @param resourceArn the resource the request is decided on
     * @param action      the action the request is decided for, e.g. "s3:GetObject"
     * @param account     the account of the caller
     * @return whether the request is refused explicitly
     */
    default boolean refuses(String resourceArn, String action, String account) {
        return false;
    }
}
