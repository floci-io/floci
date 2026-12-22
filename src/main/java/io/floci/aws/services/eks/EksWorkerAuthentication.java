package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.eks.model.AccessEntry;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.EksSessionIdentity;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Maps verified instance credentials to node identities using server-owned EC2 metadata, and the other callers of the
 * cluster's own account to the legacy cluster-admin identity. A caller acting in another account has no identity.
 */
@ApplicationScoped
class EksWorkerAuthentication {
    private final IamService iam;
    private final EksService eks;
    private final Ec2Service ec2;
    private final EksAccessEntryService entries;
    private final EmulatorConfig config;

    @Inject
    EksWorkerAuthentication(IamService iam, EksService eks, Ec2Service ec2, EksAccessEntryService entries,
                            EmulatorConfig config) {
        this.iam = iam;
        this.eks = eks;
        this.ec2 = ec2;
        this.entries = entries;
        this.config = config;
    }

    Optional<Map<String, Object>> authenticate(EksTokenValidator.VerifiedToken token, String name,
                                               String account, String region, String createdAt) {
        Optional<EksSessionIdentity> session = iam.findEksSessionIdentity(token.accessKeyId());
        // Keep the existing non-worker compatibility path. Expired/revoked temporary sessions
        // must never fall through to it after signature validation.
        if (session.isEmpty()) {
            if (IamService.isTemporaryAccessKey(token.accessKeyId())) {
                return Optional.empty();
            }
            // The legacy identity is system:masters, so only a key of the cluster's own account gets it.
            return Optional.ofNullable(token.keyAccountId())
                    .filter(owner -> owner.equals(clusterAccount(account)))
                    .flatMap(owner -> legacyIdentity());
        }
        EksSessionIdentity identity = session.get();
        if (identity.instanceId() == null) {
            // As for a long-term key: a session acts in its role's account, else in the one it belongs to.
            return Optional.ofNullable(AwsArnUtils.accountOrDefault(identity.roleArn(), identity.accountId()))
                    .filter(owner -> owner.equals(clusterAccount(account)))
                    .flatMap(owner -> legacyIdentity());
        }
        if (account == null || region == null || createdAt == null || !account.equals(identity.accountId())
                || !region.equals(token.region()) || identity.roleArn() == null || identity.roleId() == null) {
            return Optional.empty();
        }
        Optional<Cluster> cluster = eks.findAuthenticationCluster(account, region, name)
                .filter(value -> value.getArn() != null && value.getArn().equals(
                        AwsArnUtils.Arn.of("eks", region, account, "cluster/" + name).toString()))
                .filter(value -> createdAt.equals(String.valueOf(value.getCreatedAt())));
        if (cluster.isEmpty()) {
            return Optional.empty();
        }
        String roleName = identity.roleArn().substring(identity.roleArn().lastIndexOf('/') + 1);
        Optional<IamRole> role = iam.findRole(account, roleName)
                .filter(value -> identity.roleArn().equals(value.getArn()) && identity.roleId().equals(value.getRoleId()));
        if (role.isEmpty()) {
            return Optional.empty();
        }
        Optional<AccessEntry> entry;
        try {
            entry = entries.workerEntry(cluster.get(), account, identity.roleArn(), identity.roleId());
        } catch (AwsException rejected) {
            return Optional.empty();
        }
        if (entry.isEmpty()) {
            return Optional.empty();
        }
        Optional<Instance> instance = ec2.findInstanceForAccount(account, region, identity.instanceId())
                .filter(value -> value.getState() != null && "running".equals(value.getState().getName()))
                .filter(value -> region.equals(value.getRegion()))
                .filter(value -> profileMatches(value, account, roleName));
        if (instance.isEmpty()) {
            return Optional.empty();
        }
        // An EC2_LINUX entry names the node by its private DNS name, an EKS Auto Mode node's EC2 entry by
        // {{SessionName}}, which an instance profile's session is named for: the instance ID.
        String node = EksAccessEntryService.AUTO_MODE_NODE_TYPE.equals(entry.get().type())
                ? identity.instanceId() : instance.get().getPrivateDnsName();
        if (node == null || node.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(Map.of("username", "system:node:" + node,
                "uid", account + ":" + identity.roleId() + ":" + identity.instanceId(),
                "groups", List.of("system:bootstrappers", "system:nodes")));
    }

    private boolean profileMatches(Instance instance, String account, String roleName) {
        String arn = instance.getIamInstanceProfileArn();
        if (!AwsArnUtils.isArnFor(arn, "iam")) {
            return false;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!account.equals(parsed.accountId()) || !parsed.resource().startsWith("instance-profile/")) {
            return false;
        }
        return iam.findInstanceProfile(account, arn.substring(arn.lastIndexOf('/') + 1))
                .filter(profile -> arn.equals(profile.getArn()))
                .filter(profile -> List.of(roleName).equals(profile.getRoleNames())).isPresent();
    }

    /** Unscoped webhook paths predate per-account clusters, so they serve the default account. */
    private String clusterAccount(String account) {
        return account != null ? account : config.defaultAccountId();
    }

    private static Optional<Map<String, Object>> legacyIdentity() {
        return Optional.of(Map.of("username", "floci:aws-iam", "uid", "floci-aws-iam",
                "groups", List.of("system:masters")));
    }
}
