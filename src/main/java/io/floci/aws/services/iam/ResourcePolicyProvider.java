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
     * names; nothing when the resource has no policy ({@code document} null or blank), whose owner
     * {@link ResourcePolicyProviders#ownerAccount} then reads from the ARN all the same.
     */
    static List<ResourcePolicy> attached(ObjectMapper objectMapper, String resourceArn, String document) {
        if (document == null || document.isBlank()) {
            return List.of();
        }
        return List.of(new ResourcePolicy(withResource(objectMapper, document, resourceArn),
                AwsArnUtils.parse(resourceArn).accountId()));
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
     * the request's condition keys, and {@code request} its JSON body, null when it is not known. None by
     * default, for a service that keeps no grants.
     *
     * @param resourceArn the resource the request is decided on, or {@code *} when it names none
     * @param action      the action the request is decided for, e.g. "kms:Decrypt"
     * @param context     the request's condition keys
     * @param request     the request's JSON body, or null
     * @return the grantee principals, as each grant names it
     */
    default List<String> grantees(String resourceArn, String action, Map<String, List<String>> context,
                                  JsonNode request) {
        return List.of();
    }
}
