package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.eks.model.AccessEntry;
import io.floci.aws.services.eks.model.AccessPolicy;
import io.floci.aws.services.eks.model.AccessScope;
import io.floci.aws.services.eks.model.AssociateAccessPolicyRequest;
import io.floci.aws.services.eks.model.AssociatedAccessPolicy;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.CreateAccessEntryRequest;
import io.floci.aws.services.eks.model.UpdateAccessEntryRequest;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.core.storage.StorageBackend;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

/** Access-entry and access-policy management metadata; Kubernetes authorization is handled separately. */
@ApplicationScoped
public class EksAccessEntryService {
    /** The type of the access entry of an EKS Auto Mode cluster's node role. */
    static final String AUTO_MODE_NODE_TYPE = "EC2";
    static final String AUTO_MODE_NODE_USERNAME = "system:node:{{SessionName}}";
    static final String AUTO_MODE_NODE_POLICY = "AmazonEKSAutoNodePolicy";

    private final StorageBackend<String, StoredEntry> entries;
    /** Signs ListAccessPolicies tokens, so only a position this instance handed out is read back. */
    private final SignedMarkers accessPolicyMarkers = new SignedMarkers();
    private final IamService iam;
    private final Clock clock;

    @Inject
    public EksAccessEntryService(StorageFactory factory, IamService iam) {
        this(factory.create("eks", "eks-access-entries.json", new TypeReference<Map<String, StoredEntry>>() {}), iam);
    }

    EksAccessEntryService(StorageBackend<String, StoredEntry> entries, IamService iam) {
        this(entries, iam, Clock.systemUTC());
    }

    EksAccessEntryService(StorageBackend<String, StoredEntry> entries, IamService iam, Clock clock) {
        this.entries = entries;
        this.iam = iam;
        this.clock = clock;
    }

    @RegisterForReflection
    public record StoredEntry(AccessEntry entry, String principalId, String clientRequestToken,
                              List<AssociatedAccessPolicy> accessPolicies) {
        public StoredEntry {
            accessPolicies = accessPolicies == null ? List.of() : List.copyOf(accessPolicies);
        }
    }

    @RegisterForReflection
    public record Page(List<String> accessEntries, String nextToken) {}

    @RegisterForReflection
    public record PolicyPage(List<AssociatedAccessPolicy> associatedAccessPolicies, String nextToken) {}

    @RegisterForReflection
    public record AvailablePolicyPage(List<AccessPolicy> accessPolicies, String nextToken) {}

    /**
     * The access policies EKS offers, each ARN in {@code partition}. The list belongs to no cluster or
     * account, so a token is tied only to the partition. Tokens are signed, so one this instance did not
     * issue, or issued for another partition, is refused rather than read as a position in the list.
     */
    public AvailablePolicyPage listAvailableAccessPolicies(String partition, Integer maxResults, String nextToken) {
        List<AccessPolicy> policies = EksAccessPolicyCatalog.names().stream()
                .map(name -> new AccessPolicy(name, accessPolicyArn(partition, name)))
                .toList();
        PaginatedResult<AccessPolicy> page = Pagination.paginate(policies, AccessPolicy::name, pageSize(maxResults),
                nextToken, accessPolicyMarkers, "access-policies:" + partition + "\n",
                token -> invalid("Invalid nextToken"));
        return new AvailablePolicyPage(page.items(), page.nextToken());
    }

    public synchronized AssociatedAccessPolicy associate(Cluster cluster, String principal,
                                                         AssociateAccessPolicyRequest request) {
        StoredEntry stored = storedEntry(cluster, principal);
        if (request == null || request.policyArn() == null) {
            throw invalid("policyArn is required");
        }
        requireAccessPolicyArn(cluster, request.policyArn());
        AccessScope scope = accessScope(request.accessScope());
        if (!"STANDARD".equals(stored.entry().type()) && !AUTO_MODE_NODE_TYPE.equals(stored.entry().type())) {
            throw new AwsException("InvalidRequestException",
                    "Access policies can only be associated with STANDARD and EC2 access entries", 400);
        }
        double now = EpochSeconds.fromMillis(clock.millis());
        double associatedAt = stored.accessPolicies().stream()
                .filter(existing -> existing.policyArn().equals(request.policyArn()))
                .mapToDouble(AssociatedAccessPolicy::associatedAt).findFirst().orElse(now);
        AssociatedAccessPolicy association = new AssociatedAccessPolicy(request.policyArn(), scope, associatedAt, now);
        List<AssociatedAccessPolicy> policies = new ArrayList<>(stored.accessPolicies());
        policies.removeIf(existing -> existing.policyArn().equals(request.policyArn()));
        policies.add(association);
        policies.sort(Comparator.comparing(AssociatedAccessPolicy::policyArn));
        entries.put(prefix(cluster) + principal, new StoredEntry(stored.entry(), stored.principalId(),
                stored.clientRequestToken(), policies));
        return association;
    }

    public synchronized PolicyPage listAccessPolicies(Cluster cluster, String principal, Integer maxResults,
                                                      String nextToken) {
        List<AssociatedAccessPolicy> policies = storedEntry(cluster, principal).accessPolicies();
        // The newline ends the principal, so a token for role/a:b is not read as one for role/a.
        PaginatedResult<AssociatedAccessPolicy> page = Pagination.paginate(policies, AssociatedAccessPolicy::policyArn,
                pageSize(maxResults), nextToken, "policies:" + prefix(cluster) + principal + "\n",
                token -> invalid("Invalid nextToken"));
        return new PolicyPage(page.items(), page.nextToken());
    }

    public synchronized void disassociate(Cluster cluster, String principal, String policyArn) {
        StoredEntry stored = storedEntry(cluster, principal);
        requireAccessPolicyArn(cluster, policyArn);
        List<AssociatedAccessPolicy> policies = stored.accessPolicies().stream()
                .filter(existing -> !existing.policyArn().equals(policyArn)).toList();
        if (policies.size() == stored.accessPolicies().size()) {
            return; // EKS documents no error for a policy the entry does not hold
        }
        entries.put(prefix(cluster) + principal, new StoredEntry(stored.entry(), stored.principalId(),
                stored.clientRequestToken(), policies));
    }

    private StoredEntry storedEntry(Cluster cluster, String principal) {
        requireApiAccess(cluster);
        return entries.get(prefix(cluster) + principal)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Access entry not found", 404));
    }

    private static AccessScope accessScope(AccessScope scope) {
        if (scope == null || scope.type() == null) {
            throw invalid("accessScope.type is required");
        }
        List<String> namespaces = scope.namespaces() == null ? List.of() : scope.namespaces();
        if ("cluster".equals(scope.type())) {
            if (!namespaces.isEmpty()) {
                throw invalid("namespaces can only be specified for a namespace access scope");
            }
            return new AccessScope("cluster", List.of());
        }
        if (!"namespace".equals(scope.type())) {
            throw invalid("accessScope.type must be cluster or namespace");
        }
        if (namespaces.isEmpty() || namespaces.stream().anyMatch(namespace -> namespace == null || namespace.isBlank())) {
            throw invalid("A namespace access scope requires nonempty namespace names");
        }
        // Terraform models namespaces as a set, so a repeated name must not come back twice.
        return new AccessScope("namespace", List.copyOf(new LinkedHashSet<>(namespaces)));
    }

    public synchronized AccessEntry create(Cluster cluster, CreateAccessEntryRequest request) {
        requireApiAccess(cluster);
        if (request == null || request.principalArn() == null) {
            throw invalid("principalArn is required");
        }
        String type = request.type() == null ? "STANDARD" : request.type();
        if (!"STANDARD".equals(type) && !"EC2_LINUX".equals(type) && !AUTO_MODE_NODE_TYPE.equals(type)) {
            throw invalid("Floci currently supports STANDARD, EC2_LINUX and EC2 access entries");
        }
        boolean node = "EC2_LINUX".equals(type);
        if (node && (request.username() != null || request.kubernetesGroups() != null)) {
            throw invalid("EC2_LINUX entries cannot specify username or kubernetesGroups");
        }
        boolean autoModeNode = AUTO_MODE_NODE_TYPE.equals(type);
        if (autoModeNode && request.kubernetesGroups() != null) {
            throw invalid("The specified kubernetesGroups is invalid: setting kubernetesGroups is not allowed when the "
                    + "type is \"EC2\".");
        }
        if (autoModeNode && request.username() != null) {
            throw invalid("The specified username is invalid: setting username is not allowed when the type is \"EC2\".");
        }
        String principal = request.principalArn();
        AwsArnUtils.Arn arn = AwsArnUtils.isArn(principal) ? AwsArnUtils.parse(principal) : null;
        AwsArnUtils.Arn clusterArn = AwsArnUtils.parse(cluster.getArn());
        if (autoModeNode && arn != null && arn.resource().startsWith("user/")) {
            throw invalid("AccessEntry principalArn must be IAM role when using types "
                    + "[EC2_LINUX, EC2_WINDOWS, FARGATE_LINUX, HYBRID_LINUX, EC2]");
        }
        if (arn == null || !arn.partition().equals(clusterArn.partition())
                || !"iam".equals(arn.service()) || !arn.region().isEmpty() || !arn.accountId().matches("[0-9]{12}")
                || !(arn.resource().startsWith("role/") || (!node && arn.resource().startsWith("user/")))
                || arn.resource().startsWith("role/aws-service-role/")
                || principal.endsWith("/") || (node && !arn.accountId().equals(clusterArn.accountId()))) {
            throw invalid("principalArn must identify an IAM principal; EC2_LINUX requires a role in the cluster account");
        }
        String name = principal.substring(principal.lastIndexOf('/') + 1);
        boolean role = arn.resource().startsWith("role/");
        String principalId = role
                ? iam.findRole(arn.accountId(), name).filter(value -> principal.equals(value.getArn()))
                        .map(IamRole::getRoleId).orElseThrow(() -> invalid("IAM role does not exist"))
                : iam.findUser(arn.accountId(), name).filter(value -> principal.equals(value.getArn()))
                        .map(IamUser::getUserId).orElseThrow(() -> invalid("IAM user does not exist"));
        String username = node ? "system:node:{{EC2PrivateDNSName}}"
                : autoModeNode ? AUTO_MODE_NODE_USERNAME : request.username();
        if (username != null && !node && !autoModeNode) {
            requireCustomUsername(username);
        }
        if (username == null) {
            username = defaultUsername(principal);
        }
        List<String> groups = node || autoModeNode ? List.of("system:nodes")
                : request.kubernetesGroups() == null ? List.of() : request.kubernetesGroups();
        requireGroupNames(groups);
        Map<String, String> tags = request.tags() == null ? Map.of() : request.tags();
        if (tags.size() > 50 || tags.entrySet().stream().anyMatch(tag -> tag.getKey() == null
                || tag.getKey().isEmpty() || tag.getKey().length() > 128 || tag.getValue() == null
                || tag.getValue().length() > 256)) {
            throw invalid("Invalid access entry tags");
        }
        String prefix = prefix(cluster);
        String token = request.clientRequestToken();
        if (token != null) {
            for (StoredEntry stored : entries.scan(key -> key.startsWith(prefix))) {
                if (token.equals(stored.clientRequestToken())) {
                    AccessEntry previous = stored.entry();
                    if (principal.equals(previous.principalArn()) && type.equals(previous.type())
                            && username.equals(previous.username()) && groups.equals(previous.kubernetesGroups())
                            && tags.equals(previous.tags())) {
                        return previous;
                    }
                    throw invalid(EksAddonService.TOKEN_REUSED);
                }
            }
        }
        String key = prefix + principal;
        if (entries.get(key).isPresent()) {
            throw new AwsException("ResourceInUseException", "Access entry already exists", 409);
        }
        double now = EpochSeconds.fromMillis(clock.millis());
        AccessEntry entry = new AccessEntry(entryArn(cluster, arn, role), cluster.getName(), principal,
                type, username, List.copyOf(groups), Map.copyOf(tags), now, now);
        entries.put(key, new StoredEntry(entry, principalId, token, List.of()));
        return entry;
    }

    /**
     * UpdateAccessEntry: sets the username and the Kubernetes groups of the entry {@code principal} has on
     * {@code cluster}. EKS takes the two members as the entry's whole new identity, so one the request leaves out
     * goes back to its default rather than keeping its value: the username to the one EKS generates for the
     * principal, the groups to none. That is why Terraform sends both on every update
     * (hashicorp/terraform-provider-aws#36480). The entry's ARN, type, tags, creation time and access policies are
     * not part of the request and stay as they were.
     *
     * <p>Only a STANDARD entry has a username and groups of its own. Another type keeps the identity EKS generated
     * for it, and refuses a member that would change it, as CreateAccessEntry refuses to set one. A username that
     * repeats the entry's own is not checked again, so a client can resend what it read.
     */
    public synchronized AccessEntry update(Cluster cluster, String principal, UpdateAccessEntryRequest request) {
        StoredEntry stored = storedEntry(cluster, principal);
        AccessEntry current = stored.entry();
        String username = request == null ? null : request.username();
        List<String> groups = request == null ? null : request.kubernetesGroups();
        if (!"STANDARD".equals(current.type())) {
            if ((username != null && !username.equals(current.username()))
                    || (groups != null && !groups.equals(current.kubernetesGroups()))) {
                throw invalid(current.type() + " entries cannot specify username or kubernetesGroups");
            }
            username = current.username();
            groups = current.kubernetesGroups();
        }
        if (username == null) {
            username = defaultUsername(current.principalArn());
        } else if (!username.equals(current.username())) {
            requireCustomUsername(username);
        }
        groups = groups == null ? List.of() : groups;
        requireGroupNames(groups);
        AccessEntry updated = new AccessEntry(current.accessEntryArn(), current.clusterName(), current.principalArn(),
                current.type(), username, List.copyOf(groups), current.tags(), current.createdAt(),
                EpochSeconds.fromMillis(clock.millis()));
        entries.put(prefix(cluster) + principal, new StoredEntry(updated, stored.principalId(),
                stored.clientRequestToken(), stored.accessPolicies()));
        return updated;
    }

    /**
     * The username EKS gives a STANDARD entry that names none: the principal's own ARN for a user, and for a role
     * the ARN of its sessions, without the role's IAM path and with the session name left as a placeholder.
     */
    private static String defaultUsername(String principal) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(principal);
        if (!arn.resource().startsWith("role/")) {
            return principal;
        }
        return AwsArnUtils.Arn.global(arn.partition(), "sts", arn.accountId(),
                "assumed-role/" + principal.substring(principal.lastIndexOf('/') + 1) + "/{{SessionName}}").toString();
    }

    /** The username a caller may give a STANDARD entry: not blank, and outside the prefixes EKS reserves. */
    private static void requireCustomUsername(String username) {
        if (username.isBlank() || username.matches("(?s)^(system|eks|aws|amazon|iam):.*")) {
            throw invalid("Invalid username");
        }
        for (String placeholder : List.of("{{SessionName}}", "{{SessionNameRaw}}")) {
            int position = username.indexOf(placeholder);
            if (position >= 0 && !username.substring(0, position).contains(":")) {
                throw invalid("A session-name placeholder must be preceded by a colon");
            }
        }
    }

    private static void requireGroupNames(List<String> groups) {
        if (groups.stream().anyMatch(group -> group == null || group.isBlank())) {
            throw invalid("kubernetesGroups must contain nonempty strings");
        }
    }

    private static String entryArn(Cluster cluster, AwsArnUtils.Arn principal, boolean role) {
        AwsArnUtils.Arn clusterArn = AwsArnUtils.parse(cluster.getArn());
        String name = principal.resource().substring(principal.resource().lastIndexOf('/') + 1);
        return new AwsArnUtils.Arn(clusterArn.partition(), "eks", clusterArn.region(), clusterArn.accountId(),
                "access-entry/" + cluster.getName() + "/" + (role ? "role" : "user") + "/" + principal.accountId() + "/"
                        + name + "/" + UUID.randomUUID()).toString();
    }

    /**
     * Makes the access entry EKS makes for the node role when a cluster's EKS Auto Mode compute capability is turned
     * on: type {@code EC2}, username {@code system:node:{{SessionName}}}, group {@code system:nodes}, with
     * {@code AmazonEKSAutoNodePolicy} on the cluster. An entry the role already has is kept as it is. Nothing is made
     * for a cluster whose authentication mode is {@code CONFIG_MAP}, which has no access entries, or for a role IAM
     * doesn't have.
     */
    public synchronized void ensureAutoModeNodeEntry(Cluster cluster, String nodeRoleArn) {
        if (cluster.getAccessConfig() == null || "CONFIG_MAP".equals(cluster.getAccessConfig().authenticationMode())) {
            return;
        }
        ensureRoleEntry(cluster, nodeRoleArn, AUTO_MODE_NODE_TYPE, AUTO_MODE_NODE_USERNAME, List.of("system:nodes"),
                AUTO_MODE_NODE_POLICY);
    }

    /**
     * Makes the STANDARD access entry an AWS service makes for its own service-linked role {@code roleArn} on
     * {@code cluster}: the username EKS gives a role, no Kubernetes group and no access policy. A caller can't make
     * one, as the EKS user guide says ("You cannot create access entries where the principal ARN is a service linked
     * role"), so {@link #create} refuses it. The service makes it only for a cluster whose authentication mode has
     * access entries. An entry the role already has is kept as it is; nothing is made for a role IAM doesn't have.
     */
    public synchronized void ensureServiceLinkedRoleEntry(Cluster cluster, String roleArn) {
        if (roleArn != null && AwsArnUtils.isArn(roleArn)) {
            ensureRoleEntry(cluster, roleArn, "STANDARD", defaultUsername(roleArn), List.of(), null);
        }
    }

    /**
     * Stores the entry a service makes for the role {@code roleArn} on {@code cluster}, of {@code type}, with
     * {@code policyName} on the cluster when it names one. Nothing when the role has an entry or IAM has no such role.
     */
    private void ensureRoleEntry(Cluster cluster, String roleArn, String type, String username, List<String> groups,
                                 String policyName) {
        if (roleArn == null || !AwsArnUtils.isArn(roleArn)) {
            return;
        }
        String key = prefix(cluster) + roleArn;
        if (entries.get(key).isPresent()) {
            return;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(roleArn);
        String name = arn.resource().substring(arn.resource().lastIndexOf('/') + 1);
        Optional<String> roleId = arn.resource().startsWith("role/")
                ? iam.findRole(arn.accountId(), name).filter(found -> roleArn.equals(found.getArn()))
                        .map(IamRole::getRoleId)
                : Optional.empty();
        if (roleId.isEmpty()) {
            return;
        }
        double now = EpochSeconds.fromMillis(clock.millis());
        AccessEntry entry = new AccessEntry(entryArn(cluster, arn, true), cluster.getName(), roleArn, type, username,
                groups, Map.of(), now, now);
        List<AssociatedAccessPolicy> policies = policyName == null ? List.of() : List.of(new AssociatedAccessPolicy(
                accessPolicyArn(AwsArnUtils.parse(cluster.getArn()).partition(), policyName),
                new AccessScope("cluster", List.of()), now, now));
        entries.put(key, new StoredEntry(entry, roleId.get(), null, policies));
    }

    synchronized Optional<AccessEntry> workerEntry(Cluster cluster, String accountId, String principal, String roleId) {
        requireApiAccess(cluster);
        String key = prefix(cluster) + principal;
        Optional<StoredEntry> stored = entries instanceof AccountAwareStorageBackend<StoredEntry> aware
                ? aware.getForAccount(accountId, key) : entries.get(key);
        return stored.filter(value -> roleId != null && roleId.equals(value.principalId()))
                .map(StoredEntry::entry)
                .filter(entry -> "EC2_LINUX".equals(entry.type()) || AUTO_MODE_NODE_TYPE.equals(entry.type()));
    }

    public synchronized AccessEntry describe(Cluster cluster, String principal) {
        return storedEntry(cluster, principal).entry();
    }

    public synchronized void delete(Cluster cluster, String principal) {
        describe(cluster, principal);
        entries.delete(prefix(cluster) + principal);
    }

    /** Deletes the access entry {@code principal} has on {@code cluster}, when it has one. */
    public synchronized void deleteIfPresent(Cluster cluster, String principal) {
        entries.delete(prefix(cluster) + principal);
    }

    public synchronized Page list(Cluster cluster, Integer maxResults, String nextToken) {
        return list(cluster, maxResults, nextToken, null);
    }

    public synchronized Page list(Cluster cluster, Integer maxResults, String nextToken, String associatedPolicyArn) {
        requireApiAccess(cluster);
        String prefix = prefix(cluster);
        List<String> principals = entries.scan(key -> key.startsWith(prefix)).stream()
                .filter(stored -> associatedPolicyArn == null || stored.accessPolicies().stream()
                        .anyMatch(policy -> policy.policyArn().equals(associatedPolicyArn)))
                .map(stored -> stored.entry().principalArn()).toList();
        PaginatedResult<String> page = Pagination.paginate(principals, principal -> principal, pageSize(maxResults),
                nextToken, "entries:" + prefix, token -> invalid("Invalid nextToken"));
        return new Page(page.items(), page.nextToken());
    }

    public synchronized void deleteClusterEntries(Cluster cluster) {
        String prefix = prefix(cluster);
        for (StoredEntry stored : entries.scan(key -> key.startsWith(prefix))) {
            entries.delete(prefix + stored.entry().principalArn());
        }
    }

    /**
     * Applies {@code change} to the tags of the access entry {@code accessEntryArn} names on
     * {@code cluster} and returns them, or empty when the cluster has no entry with that ARN. Entries
     * are stored by principal, which the ARN does not carry whole, so the cluster's entries are
     * searched. This is how TagResource, UntagResource and ListTagsForResource reach an entry.
     */
    public synchronized Optional<Map<String, String>> retag(Cluster cluster, String accessEntryArn,
                                                            UnaryOperator<Map<String, String>> change) {
        String prefix = prefix(cluster);
        for (String key : entries.keys()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            Optional<StoredEntry> found = entries.get(key)
                    .filter(stored -> accessEntryArn.equals(stored.entry().accessEntryArn()));
            if (found.isPresent()) {
                StoredEntry stored = found.get();
                AccessEntry current = stored.entry();
                Map<String, String> tags = Map.copyOf(change.apply(current.tags() == null ? Map.of() : current.tags()));
                if (!tags.equals(current.tags())) {
                    AccessEntry retagged = new AccessEntry(current.accessEntryArn(), current.clusterName(),
                            current.principalArn(), current.type(), current.username(), current.kubernetesGroups(),
                            tags, current.createdAt(), current.modifiedAt());
                    entries.put(key, new StoredEntry(retagged, stored.principalId(), stored.clientRequestToken(),
                            stored.accessPolicies()));
                }
                return Optional.of(tags);
            }
        }
        return Optional.empty();
    }

    /**
     * The tags of the access entry of {@code cluster} in {@code account} whose ARN is {@code accessEntryArn}, read in
     * place.
     */
    Optional<Map<String, String>> tagsInAccount(String account, Cluster cluster, String accessEntryArn) {
        return entryInAccount(account, cluster, accessEntryArn).map(AccessEntry::tags);
    }

    /** The access entry of {@code cluster} in {@code account} whose ARN is {@code accessEntryArn}, read in place. */
    Optional<AccessEntry> entryInAccount(String account, Cluster cluster, String accessEntryArn) {
        String prefix = prefix(cluster);
        for (String key : entries.keys()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            Optional<AccessEntry> entry = AccountAwareStorageBackend.readInAccount(entries, account, key)
                    .map(StoredEntry::entry)
                    .filter(stored -> accessEntryArn.equals(stored.accessEntryArn()));
            if (entry.isPresent()) {
                return entry;
            }
        }
        return Optional.empty();
    }

    private static String prefix(Cluster cluster) {
        // A recreated cluster must not inherit access entries or pagination tokens from its predecessor.
        return cluster.getArn() + "/" + Objects.toString(cluster.getCreatedAt()) + "/";
    }

    private static void requireApiAccess(Cluster cluster) {
        if (cluster.getAccessConfig() == null || "CONFIG_MAP".equals(cluster.getAccessConfig().authenticationMode())) {
            throw new AwsException("InvalidRequestException", "Cluster authentication mode must be API or API_AND_CONFIG_MAP", 400);
        }
        if (cluster.getStatus() != ClusterStatus.ACTIVE) {
            throw new AwsException("InvalidRequestException", "Cluster must be ACTIVE", 400);
        }
    }

    static int pageSize(Integer maxResults) {
        int limit = maxResults == null ? 100 : maxResults;
        if (limit < 1 || limit > 100) {
            throw invalid("maxResults must be between 1 and 100");
        }
        return limit;
    }

    /** The ARN of the access policy {@code name} in {@code partition}. */
    static String accessPolicyArn(String partition, String name) {
        return new AwsArnUtils.Arn(partition, "eks", "",
                "aws", // partition-literal: the AWS-managed account, "aws" in every partition
                "cluster-access-policy/" + name).toString();
    }

    private static void requireAccessPolicyArn(Cluster cluster, String policyArn) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(policyArn);
        } catch (IllegalArgumentException e) {
            throw invalid("policyArn must identify an EKS cluster access policy");
        }
        boolean accessPolicy = arn.partition().equals(AwsArnUtils.parse(cluster.getArn()).partition())
                && arn.service().equals("eks")
                && arn.region().isEmpty()
                && arn.accountId().equals("aws") // partition-literal: the AWS-managed account, "aws" in every partition
                && arn.resource().matches("cluster-access-policy/[A-Za-z0-9]+");
        if (!accessPolicy) {
            throw invalid("policyArn must identify an EKS cluster access policy");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }
}
