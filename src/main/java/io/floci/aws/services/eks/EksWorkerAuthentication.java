package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.eks.model.AccessEntry;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.IamService.EksSessionIdentity;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Maps verified instance credentials to node identities using server-owned EC2 metadata, and the other callers of the
 * cluster's own account to the legacy cluster-admin identity. A caller acting in another account has no identity.
 *
 * <p>For a cluster whose API server also asks Floci's authorization webhook ({@link #authenticateWithAccessEntries}),
 * under IAM enforcement and an authentication mode with access entries, an IAM user or role is instead the Kubernetes
 * identity its STANDARD access entry names, as EKS authenticates it: the entry's username, its {@code {{SessionName}}}
 * and {@code {{SessionNameRaw}}} rendered as the EKS user guide says ("in {{SessionName}} the special character "@" is
 * replaced with "-" in the session name. {{SessionNameRaw}} keeps all special characters"), and its Kubernetes groups,
 * with the uid and extra values of aws-iam-authenticator, the authenticator EKS runs. A principal with no such entry
 * has none, and the account's root keeps the legacy identity in its own account, as IAM enforcement lets it through.
 */
@ApplicationScoped
class EksWorkerAuthentication {
    /** The extra value that names the access entry an identity was authenticated by, for the authorization webhook. */
    static final String ACCESS_ENTRY_EXTRA = "floci.io/access-entry";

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
        return authenticate(token, name, account, region, createdAt, false);
    }

    /** As {@link #authenticate}, for the API server of a cluster that applies its access entries. */
    Optional<Map<String, Object>> authenticateWithAccessEntries(EksTokenValidator.VerifiedToken token, String name,
                                                                String account, String region, String createdAt) {
        return authenticate(token, name, account, region, createdAt, true);
    }

    private Optional<Map<String, Object>> authenticate(EksTokenValidator.VerifiedToken token, String name,
                                                       String account, String region, String createdAt,
                                                       boolean accessEntries) {
        Optional<EksSessionIdentity> session = iam.findEksSessionIdentity(token.accessKeyId());
        // Expired/revoked temporary sessions must never fall through to a path below after signature validation.
        if (session.isEmpty() && IamService.isTemporaryAccessKey(token.accessKeyId())) {
            return Optional.empty();
        }
        if (session.isPresent() && session.get().instanceId() != null) {
            return nodeIdentity(token, session.get(), name, account, region, createdAt);
        }
        if (accessEntries) {
            Optional<Cluster> cluster = scopedCluster(name, account, region, createdAt);
            if (cluster.isEmpty()) {
                return Optional.empty();
            }
            if (entriesApply(config, cluster.get())) {
                return entryIdentity(token, cluster.get(), account);
            }
        }
        // Keep the existing non-worker compatibility path.
        if (session.isEmpty()) {
            // The legacy identity is system:masters, so only a key of the cluster's own account gets it.
            return Optional.ofNullable(token.keyAccountId())
                    .filter(owner -> owner.equals(clusterAccount(account)))
                    .flatMap(owner -> legacyIdentity());
        }
        // As for a long-term key: a session acts in its role's account, else in the one it belongs to.
        return Optional.ofNullable(AwsArnUtils.accountOrDefault(session.get().roleArn(), session.get().accountId()))
                .filter(owner -> owner.equals(clusterAccount(account)))
                .flatMap(owner -> legacyIdentity());
    }

    /**
     * Whether {@code cluster}'s access entries decide who its callers are: under IAM enforcement, which decides
     * requests on what policies give, and an authentication mode with access entries.
     */
    static boolean entriesApply(EmulatorConfig config, Cluster cluster) {
        return config.services().iam().enforcementEnabled() && cluster.getAccessConfig() != null
                && !"CONFIG_MAP".equals(cluster.getAccessConfig().authenticationMode());
    }

    /**
     * The identity the STANDARD access entry of the IAM user or role that signed {@code token} names on
     * {@code cluster}, of {@code account}; the legacy identity for the root of that account, whether a key naming no
     * IAM identity or a session of its own; none for anyone else.
     */
    private Optional<Map<String, Object>> entryIdentity(EksTokenValidator.VerifiedToken token, Cluster cluster,
                                                        String account) {
        // A long-term key is read in the account that owns it; a session is found in whichever account holds it.
        String keyAccount = token.keyAccountId() != null ? token.keyAccountId() : account;
        Optional<CallerArns> resolved = RequestScopes.callAs(keyAccount,
                () -> iam.resolveCallerArns(token.accessKeyId()));
        if (resolved.isEmpty()) {
            return Optional.ofNullable(token.keyAccountId()).filter(account::equals).flatMap(owner -> legacyIdentity());
        }
        CallerArns caller = resolved.get();
        if (CallerArns.TYPE_ACCOUNT.equals(caller.principalType())) {
            return Optional.ofNullable(AwsArnUtils.accountOrDefault(caller.principalArn(), null))
                    .filter(account::equals).flatMap(owner -> legacyIdentity());
        }
        boolean role = CallerArns.TYPE_ASSUMED_ROLE.equals(caller.principalType());
        if ((!role && !CallerArns.TYPE_USER.equals(caller.principalType())) || caller.userId() == null) {
            return Optional.empty();
        }
        // A role session's unique id is its role's, then the session's name: "AROA...:my-session".
        int colon = caller.userId().indexOf(':');
        String principalId = role && colon > 0 ? caller.userId().substring(0, colon) : caller.userId();
        String sessionName = role && colon > 0 ? caller.userId().substring(colon + 1) : "";
        Optional<AccessEntry> entry = entries.standardEntry(cluster, account, caller.principalArn(), principalId);
        if (entry.isEmpty() || entry.get().username() == null) {
            return Optional.empty();
        }
        String username = role ? entry.get().username()
                .replace("{{SessionNameRaw}}", sessionName)
                .replace("{{SessionName}}", sessionName.replace('@', '-')) : entry.get().username();
        String principalAccount = AwsArnUtils.accountOrDefault(caller.principalArn(), account);
        // aws-iam-authenticator's: the uid names the principal's account and unique id, and the extra values the
        // ARN it signed as, that ARN's canonical form (a role's, with no path), the session, key and unique id.
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("arn", List.of(caller.callerArn()));
        extra.put("canonicalArn", List.of(canonicalArn(caller, role)));
        extra.put("sessionName", List.of(sessionName));
        extra.put("accessKeyId", List.of(token.accessKeyId()));
        extra.put("principalId", List.of(caller.userId()));
        extra.put("sigs.k8s.io/aws-iam-authenticator/principalId", List.of(caller.userId()));
        extra.put(ACCESS_ENTRY_EXTRA, List.of(entries.entryMarker(username, entry.get())));
        List<String> groups = entry.get().kubernetesGroups() == null ? List.of() : entry.get().kubernetesGroups();
        return Optional.of(Map.of("username", username,
                "uid", "aws-iam-authenticator:" + principalAccount + ":" + caller.userId(),
                "groups", groups, "extra", extra));
    }

    /** A role session's ARN as aws-iam-authenticator canonicalizes it: its role's, with no path; another's as is. */
    private static String canonicalArn(CallerArns caller, boolean role) {
        return role ? AwsArnShapes.assumedRoleToRoleArn(caller.callerArn()).orElse(caller.principalArn())
                : caller.callerArn();
    }

    /**
     * The cluster the webhook path's scope names, created at {@code createdAt}: none for one deleted and made again.
     */
    Optional<Cluster> scopedCluster(String name, String account, String region, String createdAt) {
        if (name == null || account == null || region == null || createdAt == null) {
            return Optional.empty();
        }
        return eks.findAuthenticationCluster(account, region, name)
                .filter(value -> value.getArn() != null && value.getArn().equals(
                        AwsArnUtils.Arn.of("eks", region, account, "cluster/" + name).toString()))
                .filter(value -> createdAt.equals(String.valueOf(value.getCreatedAt())));
    }

    private Optional<Map<String, Object>> nodeIdentity(EksTokenValidator.VerifiedToken token,
                                                       EksSessionIdentity identity, String name, String account,
                                                       String region, String createdAt) {
        if (account == null || region == null || createdAt == null || !account.equals(identity.accountId())
                || !region.equals(token.region()) || identity.roleArn() == null || identity.roleId() == null) {
            return Optional.empty();
        }
        Optional<Cluster> cluster = scopedCluster(name, account, region, createdAt);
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
