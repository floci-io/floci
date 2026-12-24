package io.floci.aws.services.eks;

import io.floci.aws.services.eks.EksAccessPolicyPermissions.Request;
import io.floci.aws.services.eks.model.AccessScope;
import io.floci.aws.services.eks.model.AssociatedAccessPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EksAccessPolicyPermissionsTest {

    private static final String POLICY = "arn:aws:eks::aws:cluster-access-policy/";
    private static final AccessScope CLUSTER = new AccessScope("cluster", List.of());

    // Catches: the creator's policy or scope not read from the vendored file, or read as one with no rules.
    @Test
    void theClusterCreatorsPolicyIsTheVendoredClusterAdminPolicyOnTheCluster() {
        EksAccessPolicyPermissions.Creator creator = EksAccessPolicyPermissions.clusterCreator();

        assertEquals("AmazonEKSClusterAdminPolicy", creator.policy());
        assertEquals("cluster", creator.scopeType());
        assertFalse(EksAccessPolicyPermissions.rules(creator.policy()).isEmpty());
    }

    // Catches: a rule's verbs, API groups, resources, subresources or non-resource URLs matched otherwise than RBAC
    // matches a ClusterRole's, so the cluster admin policy misses a request or the view policy gives a write.
    @Test
    void aPolicysRowsAllowAsRbacReadsAClusterRolesRules() {
        List<AssociatedAccessPolicy> admin = List.of(associated("AmazonEKSClusterAdminPolicy", CLUSTER));
        List<AssociatedAccessPolicy> view = List.of(associated("AmazonEKSViewPolicy", CLUSTER));

        assertTrue(EksAccessPolicyPermissions.allows(admin,
                Request.onResource("delete", "", "rbac.authorization.k8s.io", "clusterroles", null)));
        assertTrue(EksAccessPolicyPermissions.allows(admin, Request.onPath("get", "/healthz")));
        assertTrue(EksAccessPolicyPermissions.allows(view, Request.onResource("list", "team", "", "pods", null)));
        assertTrue(EksAccessPolicyPermissions.allows(view, Request.onResource("get", "team", "", "pods", "log")));
        assertTrue(EksAccessPolicyPermissions.allows(view, Request.onResource("watch", "team", "apps", "deployments",
                null)));
        assertFalse(EksAccessPolicyPermissions.allows(view, Request.onResource("delete", "team", "", "pods", null)));
        assertFalse(EksAccessPolicyPermissions.allows(view, Request.onResource("get", "team", "", "pods", "exec")));
        assertFalse(EksAccessPolicyPermissions.allows(view, Request.onResource("get", "team", "apps", "pods", null)));
        assertFalse(EksAccessPolicyPermissions.allows(view, Request.onResource("get", "team", "", "secrets", null)));
        assertFalse(EksAccessPolicyPermissions.allows(view, Request.onPath("get", "/healthz")));
    }

    // Catches: a namespace scope applied to the whole cluster, to a request on no namespace, or with its wildcard read
    // literally rather than as the user guide's "dev-*" example has it.
    @Test
    void aNamespaceScopeAllowsOnlyRequestsInANamespaceItNames() {
        List<AssociatedAccessPolicy> view = List.of(associated("AmazonEKSAdminViewPolicy",
                new AccessScope("namespace", List.of("dev-*", "ops"))));

        assertTrue(EksAccessPolicyPermissions.allows(view, Request.onResource("get", "dev-a", "", "pods", null)));
        assertTrue(EksAccessPolicyPermissions.allows(view, Request.onResource("get", "ops", "", "pods", null)));
        assertFalse(EksAccessPolicyPermissions.allows(view, Request.onResource("get", "opsx", "", "pods", null)));
        assertFalse(EksAccessPolicyPermissions.allows(view, Request.onResource("get", "prod", "", "pods", null)));
        assertFalse(EksAccessPolicyPermissions.allows(view, Request.onResource("list", "", "", "nodes", null)));
        assertFalse(EksAccessPolicyPermissions.allows(view, Request.onPath("get", "/api")));
    }

    // Catches: associated policies not adding up, a policy the page describes in words given rules, or a row the
    // page limits to named objects applied to all of them.
    @Test
    void policiesAddUpAndRowsOrPoliciesInWordsGiveNothing() {
        Request deletePod = Request.onResource("delete", "team", "", "pods", null);
        Request getNode = Request.onResource("get", "", "", "nodes", null);
        List<AssociatedAccessPolicy> both = List.of(associated("AmazonEKSViewPolicy", CLUSTER),
                associated("AmazonEKSEditPolicy", CLUSTER));

        assertTrue(EksAccessPolicyPermissions.allows(both, deletePod));
        assertTrue(EksAccessPolicyPermissions.allows(both, Request.onResource("get", "team", "", "pods", null)));
        assertEquals(List.of(), EksAccessPolicyPermissions.rules("AmazonEKSAutoNodePolicy"));
        assertFalse(EksAccessPolicyPermissions.allows(List.of(associated("AmazonEKSAutoNodePolicy", CLUSTER)),
                getNode));
        assertFalse(EksAccessPolicyPermissions.allows(List.of(associated("AmazonEKSArgoCDClusterPolicy", CLUSTER)),
                Request.onResource("get", "argocd", "", "configmaps", null)));
        assertTrue(EksAccessPolicyPermissions.allows(List.of(associated("AmazonEKSArgoCDClusterPolicy", CLUSTER)),
                Request.onResource("get", "argocd", "", "events", null)));
    }

    private static AssociatedAccessPolicy associated(String name, AccessScope scope) {
        return new AssociatedAccessPolicy(POLICY + name, scope, 0, 0);
    }
}
