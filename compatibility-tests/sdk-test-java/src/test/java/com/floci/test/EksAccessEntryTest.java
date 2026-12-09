package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.waiters.WaiterResponse;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.*;
import software.amazon.awssdk.services.eks.waiters.EksWaiter;
import software.amazon.awssdk.services.iam.IamClient;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class EksAccessEntryTest {

    /**
     * A role is assumable by something, so its trust policy carries a statement: an empty object
     * declares none, which IAM refuses rather than stores.
     */
    private static final String TRUST_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";

    @Test
    void sdkRoundTripPaginationAndClusterCleanup() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String cluster = "access-" + suffix;
        String firstRole = "access-a-" + suffix;
        String secondRole = "access-b-" + suffix;
        try (EksClient eks = TestFixtures.eksClient(); IamClient iam = TestFixtures.iamClient()) {
            String first = iam.createRole(builder -> builder.roleName(firstRole).path("/nodes/")
                    .assumeRolePolicyDocument(TRUST_POLICY)).role().arn();
            String second = iam.createRole(builder -> builder.roleName(secondRole)
                    .assumeRolePolicyDocument(TRUST_POLICY)).role().arn();
            try {
                createCluster(eks, cluster, first);
                CreateAccessEntryRequest request = CreateAccessEntryRequest.builder().clusterName(cluster)
                        .principalArn(first).type("EC2_LINUX").tags(Map.of("team", "platform"))
                        .clientRequestToken("sdk-retry").build();
                AccessEntry entry = eks.createAccessEntry(request).accessEntry();
                assertThat(entry.username()).isEqualTo("system:node:{{EC2PrivateDNSName}}");
                assertThat(entry.kubernetesGroups()).containsExactly("system:nodes");
                assertThat(entry.createdAt()).isNotNull();
                assertThat(entry.tags()).containsEntry("team", "platform");
                assertThat(eks.createAccessEntry(request).accessEntry().accessEntryArn()).isEqualTo(entry.accessEntryArn());
                assertThat(eks.describeAccessEntry(builder -> builder.clusterName(cluster).principalArn(first))
                        .accessEntry().principalArn()).isEqualTo(first);
                eks.createAccessEntry(builder -> builder.clusterName(cluster).principalArn(second));
                AccessEntry standard = eks.describeAccessEntry(builder -> builder.clusterName(cluster)
                        .principalArn(second)).accessEntry();
                AccessEntry updated = eks.updateAccessEntry(builder -> builder.clusterName(cluster)
                        .principalArn(second).username("sdk-user").kubernetesGroups("writers", "auditors"))
                        .accessEntry();
                assertThat(updated.username()).isEqualTo("sdk-user");
                assertThat(updated.kubernetesGroups()).containsExactlyInAnyOrder("writers", "auditors");
                assertThat(updated.accessEntryArn()).isEqualTo(standard.accessEntryArn());
                assertThat(updated.modifiedAt()).isNotNull();
                assertThat(eks.describeAccessEntry(builder -> builder.clusterName(cluster).principalArn(second))
                        .accessEntry()).isEqualTo(updated);
                // EKS resets a member the request leaves out: the username to the generated one, the groups to none.
                AccessEntry regrouped = eks.updateAccessEntry(builder -> builder.clusterName(cluster)
                        .principalArn(second).kubernetesGroups("readers")).accessEntry();
                assertThat(regrouped.username()).isEqualTo(standard.username());
                assertThat(regrouped.kubernetesGroups()).containsExactly("readers");
                AccessEntry renamed = eks.updateAccessEntry(builder -> builder.clusterName(cluster)
                        .principalArn(second).username("sdk-user")).accessEntry();
                assertThat(renamed.username()).isEqualTo("sdk-user");
                assertThat(renamed.kubernetesGroups()).isEmpty();
                assertThatThrownBy(() -> eks.updateAccessEntry(builder -> builder.clusterName(cluster)
                        .principalArn(second + "-absent").username("sdk-user")))
                        .isInstanceOf(ResourceNotFoundException.class);
                String admin = TestFixtures.globalArn("eks", "aws", "cluster-access-policy/AmazonEKSClusterAdminPolicy");
                AssociateAccessPolicyResponse associated = eks.associateAccessPolicy(builder -> builder
                        .clusterName(cluster).principalArn(second).policyArn(admin)
                        .accessScope(scope -> scope.type(AccessScopeType.NAMESPACE).namespaces("dev-*", "payments")));
                assertThat(associated.principalArn()).isEqualTo(second);
                assertThat(associated.associatedAccessPolicy().associatedAt()).isNotNull();
                ListAssociatedAccessPoliciesResponse policies = eks.listAssociatedAccessPolicies(builder -> builder
                        .clusterName(cluster).principalArn(second));
                assertThat(policies.associatedAccessPolicies()).singleElement().satisfies(policy -> {
                    assertThat(policy.policyArn()).isEqualTo(admin);
                    assertThat(policy.accessScope().type()).isEqualTo(AccessScopeType.NAMESPACE);
                    assertThat(policy.accessScope().namespaces()).containsExactly("dev-*", "payments");
                });
                assertThatThrownBy(() -> eks.associateAccessPolicy(builder -> builder.clusterName(cluster)
                        .principalArn(first).policyArn(admin).accessScope(scope -> scope.type(AccessScopeType.CLUSTER))))
                        .isInstanceOf(InvalidRequestException.class);
                eks.disassociateAccessPolicy(builder -> builder.clusterName(cluster).principalArn(second).policyArn(admin));
                assertThat(eks.listAssociatedAccessPolicies(builder -> builder.clusterName(cluster).principalArn(second))
                        .associatedAccessPolicies()).isEmpty();
                // Removing a policy the entry no longer holds succeeds, like the first removal.
                eks.disassociateAccessPolicy(builder -> builder.clusterName(cluster).principalArn(second).policyArn(admin));
                ListAccessEntriesResponse page = eks.listAccessEntries(builder -> builder.clusterName(cluster).maxResults(1));
                assertThat(page.accessEntries()).hasSize(1);
                assertThat(page.nextToken()).isNotBlank();
                ListAccessEntriesResponse next = eks.listAccessEntries(builder -> builder.clusterName(cluster)
                        .maxResults(1).nextToken(page.nextToken()));
                assertThat(next.accessEntries()).hasSize(1).doesNotContain(page.accessEntries().get(0));
                assertThat(next.nextToken()).isNull();
                eks.deleteAccessEntry(builder -> builder.clusterName(cluster).principalArn(first));
                assertThatThrownBy(() -> eks.describeAccessEntry(builder -> builder.clusterName(cluster).principalArn(first)))
                        .isInstanceOf(ResourceNotFoundException.class);
                eks.deleteCluster(builder -> builder.name(cluster));
                createCluster(eks, cluster, first);
                assertThat(eks.listAccessEntries(builder -> builder.clusterName(cluster)).accessEntries()).isEmpty();
            } finally {
                eks.deleteCluster(builder -> builder.name(cluster));
                iam.deleteRole(builder -> builder.roleName(firstRole));
                iam.deleteRole(builder -> builder.roleName(secondRole));
            }
        }
    }

    private static void createCluster(EksClient eks, String name, String role) {
        eks.createCluster(builder -> builder.name(name).roleArn(role)
                .resourcesVpcConfig(VpcConfigRequest.builder().build())
                .accessConfig(CreateAccessConfigRequest.builder().authenticationMode(AuthenticationMode.API)
                        .bootstrapClusterCreatorAdminPermissions(false).build()));
        try (EksWaiter waiter = eks.waiter()) {
            WaiterResponse<DescribeClusterResponse> result = waiter.waitUntilClusterActive(
                    DescribeClusterRequest.builder().name(name).build(),
                    TestFixtures.waiterOverride(Duration.ofMinutes(3)));
            assertThat(result.matched().response())
                    .withFailMessage("Cluster %s did not become ACTIVE: %s", name, result.matched().exception())
                    .isPresent();
        }
    }
}
