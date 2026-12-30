package io.floci.aws.services.eks;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ComputeConfig;
import io.floci.aws.services.eks.model.PodIdentityAssociationSummary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

class EksPodIdentityWebhookTest {

    private static final String CLUSTER_NAME = "demo";
    private static final String ACCOUNT_ID = "123456789012";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String FLOCI_ENDPOINT = "http://floci.local:4566";

    private EksService eks;
    private EksAddonService addons;
    private EksPodIdentityAssociationService associations;
    private EksPodIdentityWebhook webhook;
    private final Map<String, Map<String, Object>> serviceAccounts = new ConcurrentHashMap<>();
    private final AtomicInteger reads = new AtomicInteger();
    private volatile EksClusterManager.ServiceAccountRead unreadable;
    private volatile CountDownLatch readGate;

    private EksPodIdentityWebhook webhook(String endpoint) {
        return webhook(endpoint, Duration.ofMillis(500));
    }

    /** A read lists the service accounts as they are when it starts, however long the cluster takes to answer. */
    private EksPodIdentityWebhook webhook(String endpoint, Duration lookupTimeout) {
        return new EksPodIdentityWebhook(eks, addons, associations, cluster -> endpoint,
                cluster -> {
                    String listed = MAPPER.writeValueAsString(Map.of("apiVersion", "v1", "kind", "List",
                            "items", List.copyOf(serviceAccounts.values())));
                    reads.incrementAndGet();
                    CountDownLatch gate = readGate;
                    if (gate != null) {
                        try {
                            gate.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    EksClusterManager.ServiceAccountRead failure = unreadable;
                    return failure != null ? failure : EksClusterManager.ServiceAccountRead.found(listed);
                },
                cluster -> "eu-west-1", lookupTimeout);
    }

    @BeforeEach
    void setUp() {
        eks = Mockito.mock(EksService.class);
        addons = Mockito.mock(EksAddonService.class);
        associations = Mockito.mock(EksPodIdentityAssociationService.class);
        webhook = webhook(FLOCI_ENDPOINT);

        Cluster cluster = new Cluster();
        cluster.setName(CLUSTER_NAME);
        when(eks.findPreRegionalCluster(ACCOUNT_ID, CLUSTER_NAME)).thenReturn(Optional.of(cluster));
        when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(true);
        when(associations.list(any(), anyString(), anyString(), any(), any()))
                .thenReturn(new EksPodIdentityAssociationService.Page(
                        List.of(inlineMock(PodIdentityAssociationSummary.class)), null));
    }

    private Map<String, Object> admissionReview(Map<String, Object> pod) {
        return Map.of(
                "apiVersion", "admission.k8s.io/v1",
                "kind", "AdmissionReview",
                "request", Map.of("uid", "req-1", "namespace", "payments", "object", pod));
    }

    private Map<String, Object> pod(String serviceAccount, List<Object> containers) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("serviceAccountName", serviceAccount);
        spec.put("containers", containers);
        return Map.of("kind", "Pod", "metadata", Map.of("name", "api"), "spec", spec);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> response(Map<String, Object> review) {
        return (Map<String, Object>) review.get("response");
    }

    private JsonNode patchOf(Map<String, Object> review) throws Exception {
        Object patch = response(review).get("patch");
        return patch == null ? null
                : MAPPER.readTree(Base64.getDecoder().decode((String) patch));
    }

    @Test
    void matchingServiceAccountIsPatched() throws Exception {
        Map<String, Object> review = webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app")))));

        assertEquals(Boolean.TRUE, response(review).get("allowed"));
        assertEquals("req-1", response(review).get("uid"));
        assertEquals("JSONPatch", response(review).get("patchType"));
        assertEquals(3, patchOf(review).size());
        Mockito.verify(associations).list(any(), eq("payments"), eq("checkout"), any(), any());
    }

    /**
     * The exact shape an AWS SDK matches on: the environment variable names and values, the mount
     * path and the token audience. A near-miss silently does nothing, so this asserts the whole
     * patch rather than probing it. Init containers get the same treatment as containers.
     */
    @Test
    void patchMatchesTheAwsPodIdentityInjectionExactly() throws Exception {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("serviceAccountName", "checkout");
        spec.put("initContainers", List.of(Map.of("name", "migrate")));
        spec.put("containers", List.of(Map.of("name", "app")));
        Map<String, Object> pod = Map.of("kind", "Pod", "spec", spec);

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID, admissionReview(pod)));

        assertEquals(MAPPER.readTree("""
                [
                  {"op":"add","path":"/spec/volumes","value":[
                    {"name":"eks-pod-identity-token","projected":{"defaultMode":420,"sources":[
                      {"serviceAccountToken":{"audience":"pods.eks.amazonaws.com",
                       "expirationSeconds":86400,"path":"eks-pod-identity-token"}}]}}]},
                  {"op":"add","path":"/spec/initContainers/0/volumeMounts","value":[
                    {"name":"eks-pod-identity-token",
                     "mountPath":"/var/run/secrets/pods.eks.amazonaws.com/serviceaccount",
                     "readOnly":true}]},
                  {"op":"add","path":"/spec/initContainers/0/env","value":[
                    {"name":"AWS_CONTAINER_CREDENTIALS_FULL_URI",
                     "value":"http://169.254.170.23/v1/credentials"},
                    {"name":"AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE",
                     "value":"/var/run/secrets/pods.eks.amazonaws.com/serviceaccount/eks-pod-identity-token"},
                    {"name":"AWS_ENDPOINT_URL","value":"http://floci.local:4566"},
                    {"name":"AWS_ENDPOINT_URL_STS","value":"http://floci.local:4566"}]},
                  {"op":"add","path":"/spec/containers/0/volumeMounts","value":[
                    {"name":"eks-pod-identity-token",
                     "mountPath":"/var/run/secrets/pods.eks.amazonaws.com/serviceaccount",
                     "readOnly":true}]},
                  {"op":"add","path":"/spec/containers/0/env","value":[
                    {"name":"AWS_CONTAINER_CREDENTIALS_FULL_URI",
                     "value":"http://169.254.170.23/v1/credentials"},
                    {"name":"AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE",
                     "value":"/var/run/secrets/pods.eks.amazonaws.com/serviceaccount/eks-pod-identity-token"},
                    {"name":"AWS_ENDPOINT_URL","value":"http://floci.local:4566"},
                    {"name":"AWS_ENDPOINT_URL_STS","value":"http://floci.local:4566"}]}
                ]"""), patch);
    }

    @Test
    void podMatchingNoAssociationIsAdmittedUnchanged() throws Exception {
        when(associations.list(any(), anyString(), anyString(), any(), any()))
                .thenReturn(new EksPodIdentityAssociationService.Page(List.of(), null));

        Map<String, Object> review = webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("unassociated", List.of(Map.of("name", "app")))));

        assertEquals(Boolean.TRUE, response(review).get("allowed"));
        assertNull(patchOf(review));
        assertFalse(response(review).containsKey("patchType"));
    }

    @Test
    void clusterWithoutThePodIdentityAgentAddonIsNotPatched() throws Exception {
        when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);

        Map<String, Object> review = webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app")))));

        assertEquals(Boolean.TRUE, response(review).get("allowed"));
        assertNull(patchOf(review));
        Mockito.verifyNoInteractions(associations);
    }

    /** An EKS Auto Mode cluster runs the agent built in, as AWS pre-installs it: its pods are patched without the add-on. */
    @Test
    void anAutoModeClusterIsPatchedWithoutThePodIdentityAgentAddon() throws Exception {
        when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);
        Cluster cluster = new Cluster();
        cluster.setName(CLUSTER_NAME);
        cluster.setComputeConfig(new ComputeConfig(true, List.of("general-purpose"),
                "arn:aws:iam::" + ACCOUNT_ID + ":role/auto-node"));
        when(eks.findPreRegionalCluster(ACCOUNT_ID, CLUSTER_NAME)).thenReturn(Optional.of(cluster));

        Map<String, Object> review = webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app")))));

        assertEquals(3, patchOf(review).size());
        Mockito.verify(associations).list(any(), eq("payments"), eq("checkout"), any(), any());
    }

    /**
     * In a cluster that turned Auto Mode on later and has no add-on, a role ARN still applies: the cluster's node kept
     * from before doesn't answer the Pod Identity address, while IAM roles for service accounts answer on every node.
     */
    @Test
    void aRoleArnAppliesWhenOnlyAutoModesBuiltInAgentWouldAnswer() throws Exception {
        when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);
        Cluster cluster = new Cluster();
        cluster.setName(CLUSTER_NAME);
        cluster.setCreatedWithAutoModeCompute(false);
        cluster.setComputeConfig(new ComputeConfig(true, List.of("general-purpose"),
                "arn:aws:iam::" + ACCOUNT_ID + ":role/auto-node"));
        when(eks.findPreRegionalCluster(ACCOUNT_ID, CLUSTER_NAME)).thenReturn(Optional.of(cluster));
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app"))))));

        assertEquals("aws-iam-token", patch.get(0).get("value").get(0).get("name").asString());
        assertFalse(patch.toString().contains("AWS_CONTAINER_CREDENTIALS_FULL_URI"), patch.toString());
    }

    /** A cluster created with Auto Mode on answers Pod Identity on its node, so Pod Identity takes precedence, as on AWS. */
    @Test
    void podIdentityTakesPrecedenceInAClusterCreatedWithAutoMode() throws Exception {
        when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);
        Cluster cluster = new Cluster();
        cluster.setName(CLUSTER_NAME);
        cluster.setCreatedWithAutoModeCompute(true);
        cluster.setComputeConfig(new ComputeConfig(true, List.of("general-purpose"),
                "arn:aws:iam::" + ACCOUNT_ID + ":role/auto-node"));
        when(eks.findPreRegionalCluster(ACCOUNT_ID, CLUSTER_NAME)).thenReturn(Optional.of(cluster));
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app"))))));

        assertEquals("eks-pod-identity-token", patch.get(0).get("value").get(0).get("name").asString());
        assertFalse(patch.toString().contains("AWS_ROLE_ARN"), patch.toString());
    }

    /** The account is in the webhook URL because the API server calls Floci with no credentials. */
    @Test
    void clusterOwnedByAnotherAccountIsNotPatched() throws Exception {
        Map<String, Object> review = webhook.review(CLUSTER_NAME, "000000000000",
                admissionReview(pod("checkout", List.of(Map.of("name", "app")))));

        assertEquals(Boolean.TRUE, response(review).get("allowed"));
        assertNull(patchOf(review));
        Mockito.verifyNoInteractions(addons, associations);
    }

    @Test
    void malformedReviewIsAdmittedRatherThanRejected() throws Exception {
        for (Map<String, Object> malformed : malformedReviews()) {
            Map<String, Object> review = webhook.review(CLUSTER_NAME, ACCOUNT_ID, malformed);
            assertEquals(Boolean.TRUE, response(review).get("allowed"), () -> "rejected " + malformed);
            assertEquals("AdmissionReview", review.get("kind"));
            assertNull(patchOf(review));
        }
        assertEquals(Boolean.TRUE, response(webhook.review(CLUSTER_NAME, ACCOUNT_ID, null)).get("allowed"));
    }

    private static List<Map<String, Object>> malformedReviews() {
        List<Map<String, Object>> reviews = new ArrayList<>();
        reviews.add(Map.of());
        reviews.add(Map.of("request", "not-an-object"));
        reviews.add(Map.of("request", Map.of("uid", "req-1")));
        reviews.add(Map.of("request", Map.of("uid", "req-1", "namespace", "payments",
                "object", Map.of("kind", "Pod"))));
        return reviews;
    }

    /**
     * A route carrying the Region reviews against that Region's cluster. The Region-less route
     * resolves the cluster created before Regional names, which registered it (#7966).
     */
    @Test
    void aRouteWithARegionReviewsAgainstThatRegionsCluster() throws Exception {
        Cluster regional = new Cluster();
        regional.setName(CLUSTER_NAME);
        when(eks.findAuthenticationCluster(ACCOUNT_ID, "eu-west-1", CLUSTER_NAME)).thenReturn(Optional.of(regional));

        Map<String, Object> review = webhook.review(CLUSTER_NAME, ACCOUNT_ID, "eu-west-1",
                admissionReview(pod("checkout", List.of(Map.of("name", "app")))));

        assertEquals(3, patchOf(review).size());
        Mockito.verify(associations).list(eq(regional), eq("payments"), eq("checkout"), any(), any());
        Mockito.verify(eks, Mockito.never()).findPreRegionalCluster(any(), any());
    }

    @Test
    void internalErrorStillAdmitsThePod() throws Exception {
        when(eks.findPreRegionalCluster(ACCOUNT_ID, CLUSTER_NAME))
                .thenThrow(new IllegalStateException("storage is gone"));

        Map<String, Object> review = webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app")))));

        assertEquals(Boolean.TRUE, response(review).get("allowed"));
        assertNull(patchOf(review));
    }

    /** The real webhook never overrides what the workload set itself. */
    @Test
    void entriesThePodAlreadyCarriesAreLeftAlone() throws Exception {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("serviceAccountName", "checkout");
        spec.put("volumes", List.of(Map.of("name", "eks-pod-identity-token")));
        spec.put("containers", List.of(Map.of(
                "name", "app",
                "volumeMounts", List.of(Map.of("name", "eks-pod-identity-token", "mountPath", "/elsewhere")),
                "env", List.of(Map.of("name", "AWS_CONTAINER_CREDENTIALS_FULL_URI", "value", "http://127.0.0.1/x")))));

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(Map.of("kind", "Pod", "spec", spec))));

        assertEquals(3, patch.size());
        assertEquals("/spec/containers/0/env/-", patch.get(0).get("path").asString());
        assertEquals("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", patch.get(0).get("value").get("name").asString());
    }

    /** A workload that points its SDK somewhere itself keeps that choice, for STS too. */
    @Test
    void endpointTheContainerSetsItselfIsKept() throws Exception {
        Map<String, Object> container = Map.of(
                "name", "app",
                "env", List.of(Map.of("name", "AWS_ENDPOINT_URL", "value", "http://proxy:8080")));

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(container)))));

        List<String> added = new ArrayList<>();
        for (JsonNode operation : patch) {
            if (operation.get("path").asString().equals("/spec/containers/0/env/-")) {
                added.add(operation.get("value").get("name").asString() + "=" + operation.get("value").get("value").asString());
            }
        }
        assertEquals(List.of(
                "AWS_CONTAINER_CREDENTIALS_FULL_URI=http://169.254.170.23/v1/credentials",
                "AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE="
                        + "/var/run/secrets/pods.eks.amazonaws.com/serviceaccount/eks-pod-identity-token"), added);
    }

    /** What {@code envFrom} brings in is unknown at admission, and an injected env entry would win over it. */
    @Test
    void containerWithEnvFromGetsCredentialsButNoEndpoint() throws Exception {
        Map<String, Object> container = Map.of(
                "name", "app",
                "envFrom", List.of(Map.of("configMapRef", Map.of("name", "aws-endpoints"))));

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(container)))));

        JsonNode env = patch.get(patch.size() - 1);
        assertEquals("/spec/containers/0/env", env.get("path").asString());
        assertEquals(MAPPER.readTree("""
                [{"name":"AWS_CONTAINER_CREDENTIALS_FULL_URI","value":"http://169.254.170.23/v1/credentials"},
                 {"name":"AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE",
                  "value":"/var/run/secrets/pods.eks.amazonaws.com/serviceaccount/eks-pod-identity-token"}]"""),
                env.get("value"));
    }

    /**
     * A pod never resolves the cluster container's /etc/hosts, and Floci's names only where the cluster hands its
     * pods Floci's DNS: an IP works anywhere, Floci's name only there.
     */
    @Test
    void endpointIsOnlyInjectedWhereAPodCanResolveIt() throws Exception {
        assertEquals("http://172.18.0.5:4566",
                EksPodIdentityWebhook.podReachableEndpoint("http://172.18.0.5:4566", () -> null));
        assertEquals("http://172.18.0.5:4566",
                EksPodIdentityWebhook.podReachableEndpoint("http://172.18.0.5:4566",
                        () -> "http://floci.example:4566"));
        assertNull(EksPodIdentityWebhook.podReachableEndpoint("http://localhost.floci.io:4566", () -> null));
        assertNull(EksPodIdentityWebhook.podReachableEndpoint("http://host.docker.internal:4566", () -> null));
        assertEquals("http://floci.example:4566",
                EksPodIdentityWebhook.podReachableEndpoint("http://floci.example:4566",
                        () -> "http://floci.example:4566"));
        assertEquals("http://localhost.floci.io:4566",
                EksPodIdentityWebhook.podReachableEndpoint("http://host.docker.internal:4566",
                        () -> "http://localhost.floci.io:4566"));

        webhook = webhook(null);
        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app"))))));

        assertEquals(2, patch.get(patch.size() - 1).get("value").size(), "credentials only");
    }

    /**
     * With the Docker host configured as a name, a cluster whose pods resolve through Floci's DNS gets that DNS's
     * name for Floci; one whose pods don't gets no endpoint.
     */
    @Test
    void aClusterWhosePodsResolveThroughFlocisDnsGetsFlocisNameWhereTheDockerHostIsAName() throws Exception {
        ContainerReachableEndpoint endpoint = Mockito.mock(ContainerReachableEndpoint.class);
        when(endpoint.baseUrl(false)).thenReturn("http://floci.example:4566");
        when(endpoint.baseUrl(true)).thenReturn("http://floci.example:4566");
        EksClusterManager clusterManager = Mockito.mock(EksClusterManager.class);
        when(clusterManager.podsResolveThroughFloci(any())).thenReturn(true);
        when(clusterManager.privateEndpointResolves()).thenReturn(true);
        webhook = new EksPodIdentityWebhook(eks, addons, associations, endpoint, clusterManager);

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app"))))));
        JsonNode env = patch.get(patch.size() - 1).get("value");
        assertEquals(4, env.size(), "credentials and both endpoint variables");
        assertEquals("AWS_ENDPOINT_URL", env.get(2).get("name").asText());
        assertEquals("http://floci.example:4566", env.get(2).get("value").asText());
        assertEquals("http://floci.example:4566", env.get(3).get("value").asText());

        // A pod resolving through its own nameservers would not find the name.
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("serviceAccountName", "checkout");
        spec.put("dnsPolicy", "None");
        spec.put("containers", List.of(Map.of("name", "app")));
        patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(Map.of("kind", "Pod", "spec", spec))));
        assertEquals(2, patch.get(patch.size() - 1).get("value").size(), "credentials only");

        // While Floci's DNS server has no address, baseUrl(true) names the Docker host, which pods don't resolve.
        when(clusterManager.privateEndpointResolves()).thenReturn(false);
        patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app"))))));
        assertEquals(2, patch.get(patch.size() - 1).get("value").size(), "credentials only");

        when(clusterManager.privateEndpointResolves()).thenReturn(true);
        when(clusterManager.podsResolveThroughFloci(any())).thenReturn(false);
        patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app"))))));
        assertEquals(2, patch.get(patch.size() - 1).get("value").size(), "credentials only");
    }

    /**
     * Cluster DNS forwards to the kubelet's resolver file, which kubelet also hands a Default pod and a host network
     * one under ClusterFirst; only a None pod names its own nameservers.
     */
    @Test
    void onlyAPodNamingItsOwnNameserversLeavesTheClustersResolvers() {
        assertTrue(EksPodIdentityWebhook.usesClusterResolvers(Map.of("spec", Map.of())));
        assertTrue(EksPodIdentityWebhook.usesClusterResolvers(Map.of("spec", Map.of("dnsPolicy", "ClusterFirst"))));
        assertTrue(EksPodIdentityWebhook.usesClusterResolvers(Map.of("spec", Map.of("hostNetwork", true))));
        assertTrue(EksPodIdentityWebhook.usesClusterResolvers(Map.of("spec",
                Map.of("hostNetwork", true, "dnsPolicy", "ClusterFirstWithHostNet"))));
        assertTrue(EksPodIdentityWebhook.usesClusterResolvers(Map.of("spec", Map.of("dnsPolicy", "Default"))));
        assertFalse(EksPodIdentityWebhook.usesClusterResolvers(Map.of("spec", Map.of("dnsPolicy", "None"))));
    }

    /** A pod resolves localhost and loopback names to itself, so they never go in as Floci's name. */
    @Test
    void aHostnameThatNamesThePodItselfIsNotInjected() {
        // Without ports: the class dials nothing (ParallelLocksInventoryTest reads host:port text as dialing).
        for (String own : List.of("http://localhost", "http://floci.localhost", "http://127.0.0.1", "http://[::1]")) {
            assertNull(EksPodIdentityWebhook.podReachableEndpoint("http://floci.example:4566", () -> own), own);
        }
        assertEquals("http://localhost.floci.io:4566", EksPodIdentityWebhook.podReachableEndpoint(
                "http://floci.example:4566", () -> "http://localhost.floci.io:4566"));
        // A name that only starts like a loopback address is a name.
        assertEquals("http://127.example.com", EksPodIdentityWebhook.podReachableEndpoint(
                "http://floci.example", () -> "http://127.example.com"));
    }

    /** A hostname URI refuses outright costs the pod only the endpoint, not its credentials. */
    @Test
    void anUnparseableHostnameLeavesThePodItsCredentials() throws Exception {
        webhook = webhook("http://floci host:4566");

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app"))))));

        assertEquals(2, patch.get(patch.size() - 1).get("value").size(), "credentials only");
    }

    /** An endpoint that can't be worked out costs the pod only the endpoint, not its credentials. */
    @Test
    void anEndpointThatFailsLeavesThePodItsCredentials() throws Exception {
        webhook = new EksPodIdentityWebhook(eks, addons, associations, cluster -> {
            throw new IllegalStateException("Docker is not answering");
        }, cluster -> EksClusterManager.ServiceAccountRead.found("{\"items\":[]}"), cluster -> "eu-west-1",
                Duration.ofMillis(500));

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app"))))));

        assertEquals(2, patch.get(patch.size() - 1).get("value").size(), "credentials only");
    }

    /** A hostname URI can't parse as a host is a name: the pod still gets its credentials and the endpoint. */
    @Test
    void aHostnameUriCannotParseIsInjectedAsAName() throws Exception {
        webhook = webhook("http://floci_aws:4566");

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app"))))));

        JsonNode env = patch.get(patch.size() - 1).get("value");
        assertEquals(4, env.size(), "credentials and both endpoint variables");
        assertEquals("http://floci_aws:4566", env.get(2).get("value").asText());
    }

    /** An IP endpoint needs no DNS, so the cluster's resolver is not even asked. */
    @Test
    void anIpEndpointIsInjectedWithoutAskingHowTheClustersPodsResolve() {
        assertEquals("http://172.18.0.5:4566", EksPodIdentityWebhook.podReachableEndpoint("http://172.18.0.5:4566",
                () -> {
                    throw new AssertionError("asked");
                }));
    }

    @Test
    void responseEchoesTheRequestApiVersion() {
        Map<String, Object> review = webhook.review(CLUSTER_NAME, ACCOUNT_ID, Map.of(
                "apiVersion", "admission.k8s.io/v1beta1",
                "request", Map.of("uid", "req-9")));

        assertEquals("admission.k8s.io/v1beta1", review.get("apiVersion"));
        assertTrue(response(review).containsKey("uid"));
    }

    // ------------------------------------------------------------
    // IAM roles for service accounts
    // ------------------------------------------------------------

    private static final String ROLE_ARN = "arn:aws:iam::123456789012:role/payments";

    private void noPodIdentity() {
        when(associations.list(any(), anyString(), anyString(), any(), any()))
                .thenReturn(new EksPodIdentityAssociationService.Page(List.of(), null));
    }

    private void serviceAccount(String name, Map<String, String> annotations) throws Exception {
        serviceAccounts.put("payments/" + name, Map.of("apiVersion", "v1", "kind", "ServiceAccount",
                "metadata", Map.of("name", name, "namespace", "payments", "annotations", annotations)));
    }

    private Map<String, Object> reviewOf(String serviceAccount) {
        return webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod(serviceAccount, List.of(Map.of("name", "app")))));
    }

    private Map<String, Object> annotatedPod(String serviceAccount, Map<String, String> annotations,
                                             Map<String, Object> spec) {
        Map<String, Object> withAccount = new LinkedHashMap<>(spec);
        withAccount.put("serviceAccountName", serviceAccount);
        return Map.of("kind", "Pod", "metadata", Map.of("name", "api", "annotations", annotations),
                "spec", withAccount);
    }

    /**
     * The upstream webhook's mutation, value for value: the projected token for STS, its read-only mount, the role
     * and token file, regional STS endpoints, and the cluster's Region, on init containers and containers alike.
     */
    @Test
    void aServiceAccountWithARoleArnGetsTheWebIdentityMutation() throws Exception {
        noPodIdentity();
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("initContainers", List.of(Map.of("name", "migrate")));
        spec.put("containers", List.of(Map.of("name", "app")));

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(annotatedPod("checkout", Map.of(), spec))));

        String env = """
                [{"name":"AWS_ROLE_ARN","value":"arn:aws:iam::123456789012:role/payments"},
                 {"name":"AWS_WEB_IDENTITY_TOKEN_FILE",
                  "value":"/var/run/secrets/eks.amazonaws.com/serviceaccount/token"},
                 {"name":"AWS_STS_REGIONAL_ENDPOINTS","value":"regional"},
                 {"name":"AWS_DEFAULT_REGION","value":"eu-west-1"},
                 {"name":"AWS_REGION","value":"eu-west-1"},
                 {"name":"AWS_ENDPOINT_URL","value":"http://floci.local:4566"},
                 {"name":"AWS_ENDPOINT_URL_STS","value":"http://floci.local:4566"}]""";
        String mount = """
                [{"name":"aws-iam-token","mountPath":"/var/run/secrets/eks.amazonaws.com/serviceaccount",
                  "readOnly":true}]""";
        assertEquals(MAPPER.readTree("""
                [
                  {"op":"add","path":"/spec/volumes","value":[
                    {"name":"aws-iam-token","projected":{"sources":[{"serviceAccountToken":
                      {"audience":"sts.amazonaws.com","expirationSeconds":86400,"path":"token"}}]}}]},
                  {"op":"add","path":"/spec/initContainers/0/volumeMounts","value":%1$s},
                  {"op":"add","path":"/spec/initContainers/0/env","value":%2$s},
                  {"op":"add","path":"/spec/containers/0/volumeMounts","value":%1$s},
                  {"op":"add","path":"/spec/containers/0/env","value":%2$s}
                ]""".formatted(mount, env)), patch);
        assertEquals(1, reads.get());
    }

    /** Pod Identity takes precedence, as the upstream webhook's container credentials do; one mutation, never both. */
    @Test
    void podIdentityTakesPrecedenceOverARoleArn() throws Exception {
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app"))))));

        assertEquals("eks-pod-identity-token", patch.get(0).get("value").get(0).get("name").asString());
        assertFalse(patch.toString().contains("AWS_ROLE_ARN"), patch.toString());
        assertEquals(0, reads.get());
    }

    /** Without the agent there is no Pod Identity mutation, so the role ARN applies. */
    @Test
    void aRoleArnAppliesWhenThePodIdentityAgentIsNotInstalled() throws Exception {
        when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(Map.of("name", "app"))))));

        assertEquals("aws-iam-token", patch.get(0).get("value").get(0).get("name").asString());
    }

    @Test
    void serviceAccountsThatCannotBeReadOrParsedLeaveThePodUnchanged() throws Exception {
        noPodIdentity();
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));

        for (EksClusterManager.ServiceAccountRead read : List.of(EksClusterManager.ServiceAccountRead.failed(),
                EksClusterManager.ServiceAccountRead.found("not json"))) {
            unreadable = read;
            Map<String, Object> review = reviewOf("checkout");

            assertEquals(Boolean.TRUE, response(review).get("allowed"));
            assertNull(response(review).get("patch"));
        }
    }

    @Test
    void aServiceAccountWithoutARoleArnOrThatDoesNotExistLeavesThePodUnchanged() throws Exception {
        noPodIdentity();
        serviceAccount("plain", Map.of("team", "payments"));

        for (String account : List.of("plain", "missing")) {
            Map<String, Object> review = webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                    admissionReview(pod(account, List.of(Map.of("name", "app")))));

            assertEquals(Boolean.TRUE, response(review).get("allowed"));
            assertNull(response(review).get("patch"), account);
        }
    }

    @Test
    void theServiceAccountAndThePodAnnotationsShapeTheToken() throws Exception {
        assertEquals(Optional.of(new EksPodIdentityWebhook.WebIdentity(ROLE_ARN, "custom", 3600, false)),
                EksPodIdentityWebhook.webIdentity(Map.of("eks.amazonaws.com/role-arn", ROLE_ARN,
                        "eks.amazonaws.com/audience", "custom", "eks.amazonaws.com/token-expiration", "7200",
                        "eks.amazonaws.com/sts-regional-endpoints", "false"),
                        Map.of("eks.amazonaws.com/token-expiration", "3600")));
        assertEquals(Optional.of(new EksPodIdentityWebhook.WebIdentity(ROLE_ARN, "sts.amazonaws.com", 600, true)),
                EksPodIdentityWebhook.webIdentity(Map.of("eks.amazonaws.com/role-arn", ROLE_ARN,
                        "eks.amazonaws.com/token-expiration", "60", "eks.amazonaws.com/sts-regional-endpoints",
                        "maybe"), Map.of()));
        assertEquals(Optional.of(new EksPodIdentityWebhook.WebIdentity(ROLE_ARN, "sts.amazonaws.com", 7200, true)),
                EksPodIdentityWebhook.webIdentity(Map.of("eks.amazonaws.com/role-arn", ROLE_ARN,
                        "eks.amazonaws.com/token-expiration", "7200"),
                        Map.of("eks.amazonaws.com/token-expiration", "soon")));
        assertEquals(Optional.of(new EksPodIdentityWebhook.WebIdentity(ROLE_ARN, "sts.amazonaws.com", 86400, true)),
                EksPodIdentityWebhook.webIdentity(Map.of("eks.amazonaws.com/role-arn", ROLE_ARN,
                        "eks.amazonaws.com/token-expiration", "a day"), Map.of()));
        assertEquals(Optional.empty(), EksPodIdentityWebhook.webIdentity(
                Map.of("eks.amazonaws.com/role-arn", " "), Map.of()));
    }

    @Test
    void theTokenTakesTheAnnotatedLifetime() throws Exception {
        noPodIdentity();
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN,
                "eks.amazonaws.com/audience", "sts.amazonaws.com", "eks.amazonaws.com/sts-regional-endpoints", "false"));

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID, admissionReview(annotatedPod("checkout",
                Map.of("eks.amazonaws.com/token-expiration", "3600"), Map.of("containers",
                        List.of(Map.of("name", "app")))))));

        assertEquals(MAPPER.readTree("""
                {"audience":"sts.amazonaws.com","expirationSeconds":3600,"path":"token"}"""),
                patch.get(0).get("value").get(0).get("projected").get("sources").get(0).get("serviceAccountToken"));
        assertFalse(patch.toString().contains("AWS_STS_REGIONAL_ENDPOINTS"), patch.toString());
    }

    /** Floci's STS exchanges a cluster's tokens for sts.amazonaws.com alone, so another audience could never work. */
    @Test
    void anAudienceFlociCannotExchangeLeavesThePodUnchanged() throws Exception {
        noPodIdentity();
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN,
                "eks.amazonaws.com/audience", "custom"));

        assertNull(response(reviewOf("checkout")).get("patch"));
    }

    /** A token volume or mount of the same name the pod brings, which would not hold the token, gets no role pair. */
    @Test
    void aTokenVolumeOrMountThatWouldNotHoldTheTokenGetsNoRolePair() throws Exception {
        noPodIdentity();
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));
        Map<String, Object> elsewhere = Map.of("name", "app",
                "volumeMounts", List.of(Map.of("name", "aws-iam-token", "mountPath", "/elsewhere")));
        Map<String, Object> inPlace = Map.of("name", "sidecar",
                "volumeMounts", List.of(Map.of("name", "aws-iam-token",
                        "mountPath", "/var/run/secrets/eks.amazonaws.com/serviceaccount")));
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("containers", List.of(elsewhere, inPlace));

        JsonNode mounted = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(annotatedPod("checkout", Map.of(), spec))));
        assertFalse(envOf(mounted, 0).contains("AWS_ROLE_ARN"), mounted.toString());
        assertTrue(envOf(mounted, 1).contains("AWS_ROLE_ARN"), mounted.toString());

        spec.put("volumes", List.of(Map.of("name", "aws-iam-token", "emptyDir", Map.of())));
        spec.put("containers", List.of(Map.of("name", "app")));
        JsonNode other = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(annotatedPod("checkout", Map.of(), spec))));
        assertFalse(envOf(other, 0).contains("AWS_ROLE_ARN"), other.toString());
        assertTrue(envOf(other, 0).contains("AWS_REGION"), other.toString());
    }

    private static String envOf(JsonNode patch, int container) {
        StringBuilder env = new StringBuilder();
        patch.forEach(operation -> {
            if (operation.get("path").asString().startsWith("/spec/containers/" + container + "/env")) {
                env.append(operation.get("value"));
            }
        });
        return env.toString();
    }

    /** A burst of pods, and the cluster's own pods of service accounts with no role, cost no read at all. */
    @Test
    void podsOfServiceAccountsAlreadyReadAreAnsweredWithoutAskingTheCluster() throws Exception {
        noPodIdentity();
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));
        serviceAccount("plain", Map.of());

        assertTrue(response(reviewOf("checkout")).containsKey("patch"));
        assertTrue(response(reviewOf("checkout")).containsKey("patch"));
        assertNull(response(reviewOf("plain")).get("patch"));
        assertEquals(1, reads.get());
    }

    /** A node too busy to answer kubectl does not keep a pod from its role. */
    @Test
    void aServiceAccountAlreadyReadIsAnsweredWhileTheClusterDoesNotAnswer() throws Exception {
        noPodIdentity();
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));
        reviewOf("checkout");
        readGate = new CountDownLatch(1);
        webhook.readKnownAccounts();

        assertTrue(response(reviewOf("checkout")).containsKey("patch"));

        readGate.countDown();
    }

    @Test
    void aServiceAccountCreatedSinceTheLastReadIsReadFor() throws Exception {
        noPodIdentity();
        serviceAccount("plain", Map.of());
        reviewOf("plain");
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));

        assertTrue(response(reviewOf("checkout")).containsKey("patch"));
        assertEquals(2, reads.get());
    }

    /**
     * The read in flight listed the service accounts before this one existed, so its pods wait for the read that
     * follows it, and they share that one read.
     */
    @Test
    void podsArrivingWhileAReadRunsShareTheReadThatFollowsIt() throws Exception {
        webhook = webhook(FLOCI_ENDPOINT, Duration.ofSeconds(10));
        noPodIdentity();
        serviceAccount("plain", Map.of());
        reviewOf("plain");
        readGate = new CountDownLatch(1);
        webhook.readKnownAccounts();
        await().atMost(Duration.ofSeconds(5)).until(() -> reads.get() == 2);
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));

        List<FutureTask<Map<String, Object>>> pods = List.of(new FutureTask<>(() -> reviewOf("checkout")),
                new FutureTask<>(() -> reviewOf("checkout")));
        List<Thread> waiting = new ArrayList<>();
        for (FutureTask<Map<String, Object>> pod : pods) {
            Thread thread = new Thread(pod);
            thread.start();
            waiting.add(thread);
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> waiting.stream()
                .allMatch(thread -> thread.getState() == Thread.State.TIMED_WAITING));
        readGate.countDown();

        for (FutureTask<Map<String, Object>> pod : pods) {
            assertTrue(response(pod.get(5, TimeUnit.SECONDS)).containsKey("patch"));
        }
        assertEquals(3, reads.get());
    }

    @Test
    void aChangedServiceAccountReachesPodsAfterTheNextBackgroundRead() throws Exception {
        noPodIdentity();
        serviceAccount("checkout", Map.of());
        assertNull(response(reviewOf("checkout")).get("patch"));
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));
        assertNull(response(reviewOf("checkout")).get("patch"));

        webhook.readKnownAccounts().get(5, TimeUnit.SECONDS);

        assertTrue(response(reviewOf("checkout")).containsKey("patch"));
    }

    @Test
    void aFailedReadKeepsWhatTheLastOneHeld() throws Exception {
        noPodIdentity();
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));
        reviewOf("checkout");
        unreadable = EksClusterManager.ServiceAccountRead.failed();

        webhook.readKnownAccounts().get(5, TimeUnit.SECONDS);

        assertTrue(response(reviewOf("checkout")).containsKey("patch"));
    }

    @Test
    void aClusterThatIsGoneIsNoLongerRead() throws Exception {
        noPodIdentity();
        reviewOf("checkout");
        when(eks.findPreRegionalCluster(ACCOUNT_ID, CLUSTER_NAME)).thenReturn(Optional.empty());

        webhook.readKnownAccounts().get(5, TimeUnit.SECONDS);
        webhook.readKnownAccounts().get(5, TimeUnit.SECONDS);

        assertEquals(1, reads.get());
    }

    /** A read that hangs, in Docker before kubectl even starts, still leaves the webhook answering in time. */
    @Test
    void aReadThatOutlastsTheLookupTimeoutLeavesThePodUnchangedAndServesLaterPods() throws Exception {
        noPodIdentity();
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));
        readGate = new CountDownLatch(1);

        Map<String, Object> review = reviewOf("checkout");
        assertEquals(Boolean.TRUE, response(review).get("allowed"));
        assertNull(response(review).get("patch"));

        readGate.countDown();
        await().atMost(Duration.ofSeconds(5)).until(() -> response(reviewOf("checkout")).containsKey("patch"));
    }

    @Test
    void aSkippedContainerIsLeftAsItIs() throws Exception {
        noPodIdentity();
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("initContainers", List.of(Map.of("name", "migrate")));
        spec.put("containers", List.of(Map.of("name", "app"), Map.of("name", "proxy")));

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID, admissionReview(annotatedPod("checkout",
                Map.of("eks.amazonaws.com/skip-containers", "migrate, proxy"), spec))));

        List<String> paths = new ArrayList<>();
        patch.forEach(operation -> paths.add(operation.get("path").asString()));
        assertEquals(List.of("/spec/volumes", "/spec/containers/0/volumeMounts", "/spec/containers/0/env"), paths);
    }

    /** As upstream, a container setting either variable of a pair gets neither, and nothing it set is overwritten. */
    @Test
    void variablesTheContainerSetsAreLeftAlone() throws Exception {
        noPodIdentity();
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));
        Map<String, Object> container = Map.of("name", "app",
                "env", List.of(Map.of("name", "AWS_WEB_IDENTITY_TOKEN_FILE", "value", "/mine"),
                        Map.of("name", "AWS_DEFAULT_REGION", "value", "us-west-2"),
                        Map.of("name", "AWS_STS_REGIONAL_ENDPOINTS", "value", "legacy"),
                        Map.of("name", "AWS_ENDPOINT_URL", "value", "http://mine")),
                "volumeMounts", List.of(Map.of("name", "aws-iam-token",
                        "mountPath", "/var/run/secrets/eks.amazonaws.com/serviceaccount")));

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(container)))));

        assertEquals(1, patch.size(), patch.toString());
        assertEquals("/spec/volumes", patch.get(0).get("path").asString());
    }

    @Test
    void anExistingEnvListIsAppendedTo() throws Exception {
        noPodIdentity();
        serviceAccount("checkout", Map.of("eks.amazonaws.com/role-arn", ROLE_ARN));
        Map<String, Object> container = Map.of("name", "app",
                "env", List.of(Map.of("name", "AWS_REGION", "value", "us-west-2")));

        JsonNode patch = patchOf(webhook.review(CLUSTER_NAME, ACCOUNT_ID,
                admissionReview(pod("checkout", List.of(container)))));

        List<String> appended = new ArrayList<>();
        patch.forEach(operation -> {
            if (operation.get("path").asString().equals("/spec/containers/0/env/-")) {
                appended.add(operation.get("value").get("name").asString());
            }
        });
        assertEquals(List.of("AWS_ROLE_ARN", "AWS_WEB_IDENTITY_TOKEN_FILE", "AWS_STS_REGIONAL_ENDPOINTS",
                "AWS_ENDPOINT_URL", "AWS_ENDPOINT_URL_STS"), appended);
    }
}
