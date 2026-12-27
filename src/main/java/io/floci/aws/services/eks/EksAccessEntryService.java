package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.eks.model.AccessConfig;
import io.floci.aws.services.eks.model.AccessEntry;
import io.floci.aws.services.eks.model.AccessPolicy;
import io.floci.aws.services.eks.model.AccessScope;
import io.floci.aws.services.eks.model.AssociateAccessPolicyRequest;
import io.floci.aws.services.eks.model.AssociatedAccessPolicy;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.CreateAccessEntryRequest;
import io.floci.aws.services.eks.model.KubernetesPolicyRule;
import io.floci.aws.services.eks.model.UpdateAccessEntryRequest;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RequestCallerResolver;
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
    /** The access scope of an association on the whole cluster, as botocore's {@code AccessScopeType} names it. */
    private static final String CLUSTER_SCOPE = "cluster";

    private final StorageBackend<String, StoredEntry> entries;
    /** Signs ListAccessPolicies tokens, so only a position this instance handed out is read back. */
    private final SignedMarkers accessPolicyMarkers = new SignedMarkers();
    /**
     * Signs the access entry a Kubernetes identity was authenticated by ({@link #entryMarker}), so the authorization
     * webhook decides a request on an entry only for an identity the token webhook gave it, not one an impersonating
     * request names.
     */
    private final SignedMarkers entryMarkers = new SignedMarkers();
    private final IamService iam;
    private final Clock clock;
    /** Who makes the current request, as the creator of a cluster it creates. */
    private final RequestCallerResolver callers;

    @Inject
    public EksAccessEntryService(StorageFactory factory, IamService iam, RequestCallerResolver callers) {
        this(factory.create("eks", "eks-access-entries.json", new TypeReference<Map<String, StoredEntry>>() {}), iam,
                Clock.systemUTC(), callers);
    }

    EksAccessEntryService(StorageBackend<String, StoredEntry> entries, IamService iam, Clock clock,
                          RequestCallerResolver callers) {
        this.entries = entries;
        this.iam = iam;
        this.clock = clock;
        this.callers = callers;
    }

    /**
     * The ARN of the IAM user or role making the current request, a principal an access entry can name, as the
     * creator of a cluster it creates; null for another caller, an account's root say.
     */
    public String requestPrincipal() {
        return callers.caller().userOrRoleArn();
    }

    /**
     * An access entry as stored, with the unique id of the principal it was made for, the token that made it, its
     * associated access policies, and the Kubernetes rules an AWS service gave its own role's entry with it.
     */
    @RegisterForReflection
    public record StoredEntry(AccessEntry entry, String principalId, String clientRequestToken,
                              List<AssociatedAccessPolicy> accessPolicies, List<KubernetesPolicyRule> rules) {
        public StoredEntry {
            accessPolicies = accessPolicies == null ? List.of() : List.copyOf(accessPolicies);
            rules = rules == null ? List.of() : List.copyOf(rules);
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
                stored.clientRequestToken(), policies, stored.rules()));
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
                stored.clientRequestToken(), policies, stored.rules()));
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
        if (CLUSTER_SCOPE.equals(scope.type())) {
            if (!namespaces.isEmpty()) {
                throw invalid("namespaces can only be specified for a namespace access scope");
            }
            return new AccessScope(CLUSTER_SCOPE, List.of());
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
        boolean role = arn.resource().startsWith("role/");
        String principalId = principalId(principal)
                .orElseThrow(() -> invalid(role ? "IAM role does not exist" : "IAM user does not exist"));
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
        entries.put(key, new StoredEntry(entry, principalId, token, List.of(), List.of()));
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
                stored.clientRequestToken(), stored.accessPolicies(), stored.rules()));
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
        ensureEntry(cluster, nodeRoleArn, AUTO_MODE_NODE_TYPE, AUTO_MODE_NODE_USERNAME, List.of("system:nodes"),
                AUTO_MODE_NODE_POLICY, CLUSTER_SCOPE, List.of(), null);
    }

    /**
     * Makes the STANDARD access entry an AWS service makes for its own service-linked role {@code roleArn} on
     * {@code cluster}: the username EKS gives a role, no Kubernetes group and no access policy, with the Kubernetes
     * {@code rules} the service gives it on the whole cluster. A caller can't make one, as the EKS user guide says
     * ("You cannot create access entries where the principal ARN is a service linked role"), so {@link #create}
     * refuses it.
     * The service makes it only for a cluster whose authentication mode has access entries. An entry the role already
     * has keeps all it has but its rules, which become {@code rules}: the role can have no entry but the one its
     * service makes, and one stored before Floci kept the service's rules with it has none. Nothing is made for a role
     * IAM doesn't have.
     */
    public synchronized void ensureServiceLinkedRoleEntry(Cluster cluster, String roleArn,
                                                          List<KubernetesPolicyRule> rules) {
        if (roleArn == null || !AwsArnUtils.isArn(roleArn)) {
            return;
        }
        String key = prefix(cluster) + roleArn;
        Optional<StoredEntry> existing = entries.get(key);
        if (existing.isEmpty()) {
            ensureEntry(cluster, roleArn, "STANDARD", defaultUsername(roleArn), List.of(), null, null, rules, null);
            return;
        }
        StoredEntry stored = existing.get();
        List<KubernetesPolicyRule> given = rules == null ? List.of() : List.copyOf(rules);
        if (!stored.rules().equals(given)) {
            entries.put(key, new StoredEntry(stored.entry(), stored.principalId(), stored.clientRequestToken(),
                    stored.accessPolicies(), given));
        }
    }

    /**
     * Makes the access entry EKS makes for the IAM user or role that created {@code cluster}, as the EKS API reference
     * describes {@code bootstrapClusterCreatorAdminPermissions} ("Specifies whether or not the cluster creator IAM
     * principal was set as a cluster admin access entry during cluster creation time. The default value is true."): a
     * STANDARD entry with the username EKS gives the principal, no Kubernetes group, and the access policy in the
     * access scope the vendored {@link EksAccessPolicyPermissions#clusterCreator()} names. The user guide has EKS make
     * it as well when a cluster that used the aws-auth ConfigMap turns access entries on ("only the access entry for
     * the original cluster creator is automatically created upon enabling access entries"). Nothing for a cluster
     * without access entries, with that permission off, or whose creator Floci didn't record as an IAM user or role,
     * nor for a principal IAM no longer has. Nor for one IAM has under the creator's ARN with an ID other than the one
     * recorded as the cluster was created: a principal deleted and created again has a new ID, and EKS stores the ID
     * with the entry, so the entry is the original creator's and gives the new one nothing. An entry the principal
     * already has is kept as it is.
     */
    public synchronized void ensureCreatorEntry(Cluster cluster) {
        AccessConfig access = cluster.getAccessConfig();
        String creator = cluster.getCreatorPrincipalArn();
        String creatorId = cluster.getCreatorPrincipalId();
        if (creator == null || creatorId == null || !AwsArnUtils.isArn(creator) || access == null
                || "CONFIG_MAP".equals(access.authenticationMode())
                || !Boolean.TRUE.equals(access.bootstrapClusterCreatorAdminPermissions())) {
            return;
        }
        EksAccessPolicyPermissions.Creator policy = EksAccessPolicyPermissions.clusterCreator();
        ensureEntry(cluster, creator, "STANDARD", defaultUsername(creator), List.of(), policy.policy(),
                policy.scopeType(), List.of(), creatorId);
    }

    /**
     * Stores the entry EKS makes for the IAM principal {@code principalArn} on {@code cluster}, of {@code type}, with
     * {@code policyName} in an access scope of {@code scopeType} when it names one, and {@code rules}. Nothing when the
     * principal has an entry, or IAM has no such role, nor such a user for a type a user can have, nor one whose ID
     * isn't {@code requiredPrincipalId} when that is given.
     */
    private void ensureEntry(Cluster cluster, String principalArn, String type, String username, List<String> groups,
                             String policyName, String scopeType, List<KubernetesPolicyRule> rules,
                             String requiredPrincipalId) {
        if (principalArn == null || !AwsArnUtils.isArn(principalArn)) {
            return;
        }
        String key = prefix(cluster) + principalArn;
        if (entries.get(key).isPresent()) {
            return;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(principalArn);
        Optional<String> principalId = "user".equals(arn.resourceType()) && !"STANDARD".equals(type)
                ? Optional.empty() : principalId(principalArn);
        if (principalId.isEmpty() || (requiredPrincipalId != null && !requiredPrincipalId.equals(principalId.get()))) {
            return;
        }
        boolean role = arn.resource().startsWith("role/");
        double now = EpochSeconds.fromMillis(clock.millis());
        AccessEntry entry = new AccessEntry(entryArn(cluster, arn, role), cluster.getName(), principalArn, type,
                username, groups, Map.of(), now, now);
        List<AssociatedAccessPolicy> policies = policyName == null ? List.of() : List.of(new AssociatedAccessPolicy(
                accessPolicyArn(AwsArnUtils.parse(cluster.getArn()).partition(), policyName),
                new AccessScope(scopeType, List.of()), now, now));
        entries.put(key, new StoredEntry(entry, principalId.get(), null, policies, rules));
    }

    /**
     * The role ID or user ID IAM has for the IAM role or user {@code principalArn}, the ID EKS stores with an access
     * entry for it; absent for another ARN, or a principal IAM doesn't have under that ARN.
     */
    public Optional<String> principalId(String principalArn) {
        if (principalArn == null || !AwsArnUtils.isArn(principalArn)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(principalArn);
        String name = arn.resourceId();
        if ("role".equals(arn.resourceType())) {
            return iam.findRole(arn.accountId(), name).filter(found -> principalArn.equals(found.getArn()))
                    .map(IamRole::getRoleId);
        }
        return "user".equals(arn.resourceType())
                ? iam.findUser(arn.accountId(), name).filter(found -> principalArn.equals(found.getArn()))
                        .map(IamUser::getUserId)
                : Optional.empty();
    }

    /**
     * The STANDARD access entry {@code principal} has on {@code cluster}, read in place in {@code accountId}, the
     * cluster's, when it was made for the IAM principal whose unique id is {@code principalId}. One made for a
     * principal since deleted is not, as the EKS user guide says of a principal made again under the same ARN: "the
     * access entry won't work. This is because even though the ARN is the same for the recreated IAM principal, the
     * roleID or userID ... is different".
     */
    synchronized Optional<AccessEntry> standardEntry(Cluster cluster, String accountId, String principal,
                                                     String principalId) {
        if (cluster.getAccessConfig() == null || "CONFIG_MAP".equals(cluster.getAccessConfig().authenticationMode())) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(entries, accountId, prefix(cluster) + principal)
                .filter(stored -> principalId != null && principalId.equals(stored.principalId()))
                .map(StoredEntry::entry)
                .filter(entry -> "STANDARD".equals(entry.type()));
    }

    /**
     * What the token webhook gives a Kubernetes identity named {@code username} that {@code entry} authenticated, so
     * {@link #allows} decides its requests on that entry: signed with this instance's key, for that username alone.
     */
    String entryMarker(String username, AccessEntry entry) {
        return entryMarkers.issue(username, entry.principalArn() + "\n" + entry.accessEntryArn());
    }

    /**
     * Whether the access policies associated with the access entry {@code marker} names, as {@link #entryMarker} gave
     * it to {@code username}, or the rules a service gave it, allow {@code request} on {@code cluster}, read in
     * {@code accountId}. Not for a marker this instance didn't give that username, nor once the entry is deleted, made
     * again or no longer STANDARD.
     */
    synchronized boolean allows(Cluster cluster, String accountId, String username, String marker,
                                EksAccessPolicyPermissions.Request request) {
        String marked = marker == null || username == null ? null : entryMarkers.cursorOf(username, marker);
        int separator = marked == null ? -1 : marked.indexOf('\n');
        if (separator < 0 || cluster.getAccessConfig() == null
                || "CONFIG_MAP".equals(cluster.getAccessConfig().authenticationMode())) {
            return false;
        }
        String principal = marked.substring(0, separator);
        String entryArn = marked.substring(separator + 1);
        return AccountAwareStorageBackend.readInAccount(entries, accountId, prefix(cluster) + principal)
                .filter(stored -> stored.entry() != null && entryArn.equals(stored.entry().accessEntryArn())
                        && "STANDARD".equals(stored.entry().type()))
                .filter(stored -> EksAccessPolicyPermissions.allows(stored.accessPolicies(), request)
                        || EksAccessPolicyPermissions.allowedBy(stored.rules(), request))
                .isPresent();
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
                            stored.accessPolicies(), stored.rules()));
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
        return AwsArnUtils.Arn.global(partition, "eks",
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
