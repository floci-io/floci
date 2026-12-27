package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.eks.model.AccessScope;
import io.floci.aws.services.eks.model.AssociatedAccessPolicy;
import io.floci.aws.services.eks.model.KubernetesPolicyRule;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The Kubernetes permissions each Amazon EKS access policy gives, and the access policy of the entry EKS makes for a
 * cluster's creator, as {@code tools/aws/regen_eks_access_policy_permissions.py} vendors them in {@value #RESOURCE}
 * from the EKS user guide's "Review access policy permissions" page and the EKS best practices guide's section on the
 * cluster creator's cluster-admin permission.
 *
 * <p>A policy's rows are the rules of a Kubernetes ClusterRole, keyed as RBAC's {@code PolicyRule}, and a request is
 * allowed by one as Kubernetes' RBAC authorizer allows it: its verb, and for a resource its API group and its resource
 * (with its subresource, or {@code *}{@code /}subresource), or for a non-resource URL its path or a prefix ending in
 * {@code *}, each matched by the value or {@code *}. An association applies within its access scope: the whole cluster,
 * or the namespaces it names, where the EKS user guide lets a name hold wildcards ("You can use wildcard characters for
 * a namespace name. For example, if you want to scope an access policy to all namespaces that start with dev-, you can
 * specify dev-* as a namespace name"), so a request on no namespace, or on none of them, is outside it. Several
 * associated policies add up ("If you associate multiple access policies, the access entry's IAM principal has all
 * permissions included in all associated access policies"). A row the page limits in words to some objects of its
 * resources (its qualifier) names them in no form a request carries, so it gives nothing, as a policy the page
 * describes in words only does.
 */
final class EksAccessPolicyPermissions {

    static final String RESOURCE = "aws/eks-access-policy-permissions.json";

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String ANY = "*";

    /**
     * What a {@code SubjectAccessReview} asks about: a verb on a resource of an API group, in a namespace or none, or,
     * with a {@code path}, a verb on a non-resource URL.
     */
    record Request(String verb, String namespace, String group, String resource, String subresource, String path) {

        Request {
            verb = verb == null ? "" : verb;
            namespace = namespace == null ? "" : namespace;
            group = group == null ? "" : group;
            resource = resource == null ? "" : resource;
            subresource = subresource == null ? "" : subresource;
        }

        static Request onResource(String verb, String namespace, String group, String resource, String subresource) {
            return new Request(verb, namespace, group, resource, subresource, null);
        }

        static Request onPath(String verb, String path) {
            return new Request(verb, null, null, null, null, path == null ? "" : path);
        }

        boolean resourceRequest() {
            return path == null;
        }
    }

    /** The access policy, by name, and the access scope type of the entry EKS makes for a cluster's creator. */
    record Creator(String policy, String scopeType) {}

    private EksAccessPolicyPermissions() {}

    /** The access policy, and its access scope type, the entry EKS makes for a cluster's creator has. */
    static Creator clusterCreator() {
        return Loaded.CREATOR;
    }

    /** The rules the access policy named {@code policy} gives: none for one the page gives no table, or names not. */
    static List<KubernetesPolicyRule> rules(String policy) {
        return Loaded.RULES.getOrDefault(policy, List.of());
    }

    /** Whether one of {@code policies}, within its access scope, allows {@code request}. */
    static boolean allows(List<AssociatedAccessPolicy> policies, Request request) {
        for (AssociatedAccessPolicy policy : policies) {
            if (!AwsArnUtils.isArn(policy.policyArn()) || !inScope(policy.accessScope(), request)) {
                continue;
            }
            if (allowedBy(rules(AwsArnUtils.parse(policy.policyArn()).resourceId()), request)) {
                return true;
            }
        }
        return false;
    }

    /** Whether one of {@code rules}, which apply to the whole cluster, allows {@code request}. */
    static boolean allowedBy(List<KubernetesPolicyRule> rules, Request request) {
        return rules.stream().anyMatch(rule -> allows(rule, request));
    }

    /**
     * Whether {@code request} is within {@code scope}: anywhere for the cluster, which names no namespace, and for
     * namespaces only a request on a resource in one whose name a scope's name, with its wildcards, matches.
     */
    static boolean inScope(AccessScope scope, Request request) {
        List<String> namespaces = scope == null || scope.namespaces() == null ? List.of() : scope.namespaces();
        if (namespaces.isEmpty()) {
            return scope != null;
        }
        if (!request.resourceRequest() || request.namespace().isEmpty()) {
            return false;
        }
        return namespaces.stream().anyMatch(name -> name != null && glob(name).matcher(request.namespace()).matches());
    }

    /** A namespace name of an access scope as a pattern, where each {@code *} stands for any run of characters. */
    private static Pattern glob(String name) {
        return Pattern.compile(Arrays.stream(name.split(Pattern.quote(ANY), -1)).map(Pattern::quote)
                .collect(Collectors.joining(".*")));
    }

    private static boolean allows(KubernetesPolicyRule rule, Request request) {
        if (!matches(rule.verbs(), request.verb())) {
            return false;
        }
        if (!request.resourceRequest()) {
            return pathMatches(rule.nonResourceURLs(), request.path());
        }
        String resource = request.subresource().isEmpty() ? request.resource()
                : request.resource() + "/" + request.subresource();
        return matches(rule.apiGroups(), request.group())
                && resourceMatches(rule.resources(), resource, request.subresource());
    }

    private static boolean matches(List<String> values, String value) {
        return values.contains(ANY) || values.contains(value);
    }

    private static boolean resourceMatches(List<String> resources, String resource, String subresource) {
        for (String allowed : resources) {
            if (allowed.equals(ANY) || allowed.equals(resource)
                    || (!subresource.isEmpty() && allowed.equals(ANY + "/" + subresource))) {
                return true;
            }
        }
        return false;
    }

    private static boolean pathMatches(List<String> paths, String path) {
        for (String allowed : paths) {
            if (allowed.equals(ANY) || allowed.equals(path)
                    || (allowed.endsWith(ANY) && path.startsWith(allowed.substring(0, allowed.length() - 1)))) {
                return true;
            }
        }
        return false;
    }

    private static final class Loaded {
        static final Map<String, List<KubernetesPolicyRule>> RULES = new HashMap<>();
        static final Creator CREATOR;

        static {
            JsonNode document = VendoredResources.read(RESOURCE, "EKS access policy permissions", JSON::readTree);
            for (JsonNode policy : document.path("accessPolicies")) {
                List<KubernetesPolicyRule> rules = new ArrayList<>();
                for (JsonNode row : policy.path("rules")) {
                    if (!row.has("qualifier")) {
                        // A row is keyed as the rule is: RBAC's PolicyRule.
                        rules.add(JSON.treeToValue(row, KubernetesPolicyRule.class));
                    }
                }
                RULES.put(policy.path("name").asString(), List.copyOf(rules));
            }
            JsonNode creator = document.path("clusterCreator");
            CREATOR = new Creator(creator.path("policy").asString(),
                    creator.path("accessScope").path("type").asString());
            if (!RULES.containsKey(CREATOR.policy()) || CREATOR.scopeType().isEmpty()) {
                throw new IllegalStateException(RESOURCE + " gives the cluster creator no access policy with rules");
            }
        }
    }
}
