package io.floci.aws.services.eks;

import io.floci.aws.services.eks.model.AccessConfig;
import io.floci.aws.services.eks.model.AccessEntry;
import io.floci.aws.services.eks.model.AccessScope;
import io.floci.aws.services.eks.model.AssociateAccessPolicyRequest;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.CreateAccessEntryRequest;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EksAuthorizationWebhookControllerTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String CREATED = "2026-09-17T00:00:00Z";
    private static final String USER = "arn:aws:iam::" + ACCOUNT + ":user/jane";
    private static final String VIEW = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSViewPolicy";

    private final IamService iam = mock(IamService.class);
    private final EksWorkerAuthentication authentication = mock(EksWorkerAuthentication.class);
    private final EksAccessEntryService entries = new EksAccessEntryService(new InMemoryStorage<>(), iam,
            Clock.systemUTC(), mock(RequestCallerResolver.class));
    private final EksAuthorizationWebhookController controller =
            new EksAuthorizationWebhookController(authentication, entries);
    private final Cluster cluster = new Cluster();
    private String marker;

    @BeforeEach
    void setUp() {
        cluster.setName("demo");
        cluster.setArn("arn:aws:eks:" + REGION + ":" + ACCOUNT + ":cluster/demo");
        cluster.setCreatedAt(Instant.parse(CREATED));
        cluster.setStatus(ClusterStatus.ACTIVE);
        cluster.setAccessConfig(new AccessConfig("API", false));
        when(iam.findUser(ACCOUNT, "jane")).thenReturn(Optional.of(new IamUser("AIDAJANE", "jane", "/", USER)));
        when(authentication.scopedCluster("demo", ACCOUNT, REGION, CREATED)).thenReturn(Optional.of(cluster));
        AccessEntry entry = entries.create(cluster, new CreateAccessEntryRequest(USER, "STANDARD", "jane", null, null,
                null));
        entries.associate(cluster, USER, new AssociateAccessPolicyRequest(VIEW, new AccessScope("cluster",
                List.of())));
        marker = entries.entryMarker("jane", entry);
    }

    // Catches: a request the caller's access policies allow not allowed, or a SubjectAccessReview answered in another
    // version than the API server asked in.
    @Test
    void aRequestTheEntrysPoliciesAllowIsAllowed() {
        Map<?, ?> answer = review("demo", Map.of("apiVersion", "authorization.k8s.io/v1beta1", "spec", Map.of(
                "user", "jane", "extra", Map.of(EksWorkerAuthentication.ACCESS_ENTRY_EXTRA, List.of(marker)),
                "resourceAttributes", Map.of("verb", "list", "namespace", "team", "group", "", "resource", "pods"))));

        assertEquals("authorization.k8s.io/v1beta1", answer.get("apiVersion"));
        assertEquals("SubjectAccessReview", answer.get("kind"));
        assertEquals(Map.of("allowed", true), answer.get("status"));
    }

    // Catches: a denial where EKS gives no opinion, so RBAC could not allow the request; or a request allowed without
    // a signed entry, as an impersonating one is, on another cluster's path, or for what no policy gives.
    @Test
    void anyOtherRequestGetsNoOpinion() {
        Map<String, Object> pods = Map.of("verb", "list", "namespace", "team", "group", "", "resource", "pods");
        Map<String, Object> marked = Map.of(EksWorkerAuthentication.ACCESS_ENTRY_EXTRA, List.of(marker));

        assertEquals(Map.of("allowed", false), review("demo", Map.of("spec", Map.of("user", "jane",
                "resourceAttributes", pods))).get("status"));
        assertEquals(Map.of("allowed", false), review("demo", Map.of("spec", Map.of("user", "jane",
                "extra", Map.of(EksWorkerAuthentication.ACCESS_ENTRY_EXTRA, List.of(marker, marker)),
                "resourceAttributes", pods))).get("status"));
        assertEquals(Map.of("allowed", false), review("other", Map.of("spec", Map.of("user", "jane",
                "extra", marked, "resourceAttributes", pods))).get("status"));
        assertEquals(Map.of("allowed", false), review("demo", Map.of("spec", Map.of("user", "jane",
                "extra", marked, "resourceAttributes", Map.of("verb", "delete", "namespace", "team", "group", "",
                        "resource", "pods")))).get("status"));
        assertEquals(Map.of("allowed", false), review("demo", Map.of("spec", Map.of("user", "jane",
                "extra", marked, "nonResourceAttributes", Map.of("verb", "get", "path", "/healthz")))).get("status"));
        assertEquals(Map.of("allowed", false), review("demo", Map.of()).get("status"));
    }

    private Map<?, ?> review(String clusterName, Map<String, Object> review) {
        return (Map<?, ?>) controller.review(clusterName, ACCOUNT, REGION, CREATED, review).getEntity();
    }
}
