package io.floci.aws.core.common;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.AccessScopeType;
import software.amazon.awssdk.services.eks.model.AssociatedAccessPolicy;
import software.amazon.awssdk.services.eks.model.EksException;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An access entry request is checked with the members the Service Authorization Reference says its keys hold: a
 * CreateAccessEntry with its {@code principalArn}, {@code type}, {@code kubernetesGroups} and {@code username} as
 * {@code eks:principalArn}, {@code eks:accessEntryType}, {@code eks:kubernetesGroups} and {@code eks:username}, and an
 * AssociateAccessPolicy with its {@code policyArn} and each namespace of its scope as {@code eks:policyArn} and
 * {@code eks:namespaces}, a member the request leaves out naming nothing, a DisassociateAccessPolicy with the
 * {@code policyArn} its path carries as {@code eks:policyArn}, and a request on an access entry with what the entry
 * records, or on its cluster's entries where the cluster holds none for the principal.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EksAccessEntryConditionsIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String VIEW = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSViewPolicy";
    private static final String ADMIN = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSAdminPolicy";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anAccessEntryIsCreatedOnlyForThePrincipalTypeGroupsAndUsernameAPolicyAllows() {
        try (Fixture f = new Fixture()) {
            String allowed = f.role("allowed");
            String other = f.role("other");
            f.policy("""
                    {"Effect":"Allow","Action":"eks:CreateAccessEntry","Resource":"*","Condition":{
                     "ArnEquals":{"eks:principalArn":"%s"},"StringEquals":{"eks:accessEntryType":"STANDARD"},
                     "ForAllValues:StringEquals":{"eks:kubernetesGroups":["viewers"]}}}""".formatted(allowed));
            denied(() -> f.client.createAccessEntry(r -> r.clusterName(f.cluster).principalArn(other).type("STANDARD")));
            denied(() -> f.client.createAccessEntry(r -> r.clusterName(f.cluster).principalArn(allowed)
                    .type("STANDARD").kubernetesGroups("viewers", "admins")));
            // A request naming no type carries no eks:accessEntryType for StringEquals to match.
            denied(() -> f.client.createAccessEntry(r -> r.clusterName(f.cluster).principalArn(allowed)));
            f.client.createAccessEntry(r -> r.clusterName(f.cluster).principalArn(allowed).type("STANDARD")
                    .kubernetesGroups("viewers"));

            // An explicit deny on a username holds against an allow of every entry.
            String named = f.role("named");
            f.policy("""
                    {"Effect":"Allow","Action":"eks:CreateAccessEntry","Resource":"*"},
                    {"Effect":"Deny","Action":"eks:CreateAccessEntry","Resource":"*",
                     "Condition":{"StringEquals":{"eks:username":"cluster-admin"}}}""");
            denied(() -> f.client.createAccessEntry(r -> r.clusterName(f.cluster).principalArn(named)
                    .username("cluster-admin")));
            f.client.createAccessEntry(r -> r.clusterName(f.cluster).principalArn(named).username("viewer"));
        }
    }

    @Test
    void anAccessPolicyIsAssociatedOnlyAsThePolicyAndNamespacesAPolicyAllows() {
        try (Fixture f = new Fixture()) {
            String principal = f.role("associated");
            f.admin.createAccessEntry(r -> r.clusterName(f.cluster).principalArn(principal));
            f.policy("""
                    {"Effect":"Allow","Action":"eks:AssociateAccessPolicy","Resource":"*","Condition":{
                     "ArnEquals":{"eks:policyArn":"%s"},
                     "ForAllValues:StringEquals":{"eks:namespaces":["team-a","team-b"]}}}""".formatted(VIEW));
            denied(() -> f.associate(principal, ADMIN, "team-a"));
            denied(() -> f.associate(principal, VIEW, "team-a", "kube-system"));
            f.associate(principal, VIEW, "team-a", "team-b");

            // A cluster scope names no namespace, so a Null check on eks:namespaces refuses it.
            f.policy("""
                    {"Effect":"Allow","Action":"eks:AssociateAccessPolicy","Resource":"*",
                     "Condition":{"Null":{"eks:namespaces":"false"}}}""");
            denied(() -> f.client.associateAccessPolicy(r -> r.clusterName(f.cluster).principalArn(principal)
                    .policyArn(VIEW).accessScope(s -> s.type(AccessScopeType.CLUSTER))));
            f.associate(principal, VIEW, "team-a");
        }
    }

    /** DisassociateAccessPolicy carries its {@code policyArn} in its path, which {@code eks:policyArn} is read from. */
    @Test
    void anAccessPolicyIsDisassociatedOnlyAsThePolicyArnInItsPathAllows() {
        try (Fixture f = new Fixture()) {
            String principal = f.role("disassociated");
            f.admin.createAccessEntry(r -> r.clusterName(f.cluster).principalArn(principal));
            f.admin.associateAccessPolicy(r -> r.clusterName(f.cluster).principalArn(principal).policyArn(VIEW)
                    .accessScope(s -> s.type(AccessScopeType.CLUSTER)));
            f.admin.associateAccessPolicy(r -> r.clusterName(f.cluster).principalArn(principal).policyArn(ADMIN)
                    .accessScope(s -> s.type(AccessScopeType.CLUSTER)));
            f.policy("""
                    {"Effect":"Allow","Action":"eks:DisassociateAccessPolicy","Resource":"*",
                     "Condition":{"ArnEquals":{"eks:policyArn":"%s"}}}""".formatted(VIEW));
            denied(() -> f.client.disassociateAccessPolicy(r -> r.clusterName(f.cluster).principalArn(principal)
                    .policyArn(ADMIN)));
            f.client.disassociateAccessPolicy(r -> r.clusterName(f.cluster).principalArn(principal).policyArn(VIEW));
            assertEquals(List.of(ADMIN), f.admin.listAssociatedAccessPolicies(r -> r.clusterName(f.cluster)
                    .principalArn(principal)).associatedAccessPolicies().stream()
                    .map(AssociatedAccessPolicy::policyArn).toList());
        }
    }

    /**
     * An access entry a request names by its cluster and its principal, which names one entry of the cluster, is
     * checked as the entry EKS holds: on its own ARN, and with the keys the Service Reference gives an access entry
     * read from what it records, its type, cluster, groups, principal and username.
     */
    @Test
    void anAccessEntryIsCheckedOnItsOwnArnAndWithWhatItRecords() {
        try (Fixture f = new Fixture()) {
            String viewer = f.role("viewer");
            String admin = f.role("admin");
            String viewerEntry = f.admin.createAccessEntry(r -> r.clusterName(f.cluster).principalArn(viewer)
                    .type("STANDARD").username("viewer").kubernetesGroups("viewers")).accessEntry().accessEntryArn();
            f.admin.createAccessEntry(r -> r.clusterName(f.cluster).principalArn(admin).type("STANDARD")
                    .username("admin").kubernetesGroups("admins"));
            f.policy("""
                    {"Effect":"Allow","Action":"eks:DescribeAccessEntry","Resource":"%s"}""".formatted(viewerEntry));
            f.client.describeAccessEntry(r -> r.clusterName(f.cluster).principalArn(viewer));
            denied(() -> f.client.describeAccessEntry(r -> r.clusterName(f.cluster).principalArn(admin)));

            f.policy("""
                    {"Effect":"Allow","Action":"eks:ListAssociatedAccessPolicies","Resource":"*","Condition":{
                     "StringEquals":{"eks:username":"viewer","eks:accessEntryType":"STANDARD","eks:clusterName":"%s"},
                     "ForAllValues:StringEquals":{"eks:kubernetesGroups":["viewers"]},
                     "Null":{"eks:kubernetesGroups":"false"}}}""".formatted(f.cluster));
            f.client.listAssociatedAccessPolicies(r -> r.clusterName(f.cluster).principalArn(viewer));
            denied(() -> f.client.listAssociatedAccessPolicies(r -> r.clusterName(f.cluster).principalArn(admin)));

            f.policy("""
                    {"Effect":"Allow","Action":"eks:DeleteAccessEntry","Resource":"*"},
                    {"Effect":"Deny","Action":"eks:DeleteAccessEntry","Resource":"*",
                     "Condition":{"ArnEquals":{"eks:principalArn":"%s"}}}""".formatted(admin));
            denied(() -> f.client.deleteAccessEntry(r -> r.clusterName(f.cluster).principalArn(admin)));
            f.client.deleteAccessEntry(r -> r.clusterName(f.cluster).principalArn(viewer));
        }
    }

    /**
     * A request naming an entry its cluster holds none of is checked on the cluster's entries, so a policy on them lets
     * it reach the handler, which answers that the entry is not found.
     */
    @Test
    void aMissingAccessEntryIsCheckedOnItsClustersEntries() {
        try (Fixture f = new Fixture()) {
            String nobody = f.role("nobody");
            f.policy("""
                    {"Effect":"Allow","Action":"eks:DescribeAccessEntry",
                     "Resource":"arn:aws:eks:us-east-1:%s:access-entry/%s/*"}""".formatted(ACCOUNT, f.cluster));
            EksException error = assertThrows(EksException.class,
                    () -> f.client.describeAccessEntry(r -> r.clusterName(f.cluster).principalArn(nobody)));
            assertEquals(404, error.statusCode());
            assertEquals("ResourceNotFoundException", error.awsErrorDetails().errorCode());
            denied(() -> f.client.describeAccessEntry(r -> r.clusterName(f.cluster + "-other").principalArn(nobody)));
        }
    }

    private static void denied(Runnable call) {
        EksException error = assertThrows(EksException.class, call::run);
        assertEquals(403, error.statusCode());
        assertEquals("AccessDeniedException", error.awsErrorDetails().errorCode());
    }

    /** A user, its clients and an API-mode cluster an administrator creates, removed afterwards. */
    private final class Fixture implements AutoCloseable {
        final String user = "eks-access-" + UUID.randomUUID();
        final String cluster = "access-" + UUID.randomUUID();
        final EksClient admin;
        final EksClient client;

        Fixture() {
            UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                    auth(ACCOUNT, "iam"), user);
            String clusterRole = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/",
                    user + "-cluster", EMPTY_POLICY_DOCUMENT);
            admin = AwsTestClients.create(EksClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
            try {
                client = AwsTestClients.create(EksClient.builder(), credentials.accessKeyId(),
                        credentials.secretAccessKey(), Region.US_EAST_1, endpoint);
                admin.createCluster(r -> r.name(cluster).roleArn(clusterRole)
                        .accessConfig(a -> a.authenticationMode("API_AND_CONFIG_MAP")));
            } catch (RuntimeException e) {
                admin.close();
                throw e;
            }
        }

        /** A role of a name made from {@code name}, removed afterwards; its ARN. */
        String role(String name) {
            return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/",
                    name + "-" + UUID.randomUUID().toString().substring(0, 8), EMPTY_POLICY_DOCUMENT);
        }

        void policy(String statements) {
            EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), user, "conditions",
                    "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
        }

        void associate(String principal, String policy, String... namespaces) {
            client.associateAccessPolicy(r -> r.clusterName(cluster).principalArn(principal).policyArn(policy)
                    .accessScope(s -> s.type(AccessScopeType.NAMESPACE).namespaces(List.of(namespaces))));
        }

        @Override
        public void close() {
            try {
                admin.deleteCluster(r -> r.name(cluster));
            } finally {
                client.close();
                admin.close();
            }
        }
    }
}
