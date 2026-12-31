package io.floci.aws.services.ram;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.aws.services.ram.model.PrincipalAssociation;
import io.floci.aws.services.ram.model.ResourceShare;
import io.floci.aws.services.ram.model.ResourceShareAssociation;
import io.floci.aws.services.ram.model.ResourceShareInvitation;
import io.floci.aws.services.ram.model.SharePermission;
import io.floci.aws.services.ram.model.SharedResource;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * AWS Resource Access Manager (RAM) business logic.
 *
 * <p>Covers {@code EnableSharingWithAwsOrganization} plus the resource-share reads LZA's
 * TGW share flow performs: the owning account registers a share (from the
 * {@code AWS::RAM::ResourceShare} CFN provisioner), and accepting accounts page
 * GetResourceShareInvitations, find the share via GetResourceShares(OTHER-ACCOUNTS), and read
 * the shared ARNs via ListResources.
 *
 * <p>Visibility is principal-aware: an owner sees its own shares, an account principal sees a
 * share only while its invitation is pending or accepted, and organization/OU principals are
 * visible only to members resolved through the existing Organizations service. This same rule
 * is used by GetResourceShares, ListResources, and ListPrincipals so filtering one operation
 * cannot leak metadata through another.
 *
 * <p>Mutations remain owner-only, and a non-owner gets the same UnknownResourceException a
 * never-created ARN gets.
 */
@ApplicationScoped
public class RamService implements StoredResourceArns {

    private static final String ORGANIZATION_SHARING_KEY = "sharing-with-organization-enabled";
    /** The modeled ResourceShareStatus enum. */
    private static final List<String> SHARE_STATUSES =
            List.of("PENDING", "ACTIVE", "FAILED", "DELETING", "DELETED");
    private static final List<String> ASSOCIATION_TYPES = List.of("PRINCIPAL", "RESOURCE", "SOURCE");
    private static final List<String> ASSOCIATION_STATUSES = List.of("ASSOCIATING", "ASSOCIATED", "FAILED",
            "DISASSOCIATING", "DISASSOCIATED", "SUSPENDED", "SUSPENDING", "RESTORING");
    /** The owner segment of an AWS managed permission ARN. */
    private static final String MANAGED_PERMISSION_OWNER = "aws";
    /**
     * Creation and update time reported for every AWS managed permission. It is fixed so the same
     * permission reports the same times in every share and does not move when a share changes.
     */
    private static final Instant MANAGED_PERMISSION_TIME = Instant.parse("2018-11-14T00:00:00Z");
    private static final String RESOURCE_SHARE_PREFIX = "resource-share/";
    /** An AWS account id, as opposed to an organization/OU principal ARN. */
    private static final Pattern ACCOUNT_ID_PRINCIPAL = Pattern.compile("\\d{12}");

    private final StorageFactory storageFactory;
    private final OrganizationsService organizationsService;
    private final Clock clock;
    private StorageBackend<String, ResourceShare> shares;
    private StorageBackend<String, Boolean> settings;
    private StorageBackend<String, ResourceShareInvitation> invitations;

    @Inject
    public RamService(StorageFactory storageFactory, OrganizationsService organizationsService) {
        this(storageFactory, organizationsService, Clock.systemUTC());
    }

    RamService(StorageFactory storageFactory, OrganizationsService organizationsService, Clock clock) {
        this.storageFactory = storageFactory;
        this.organizationsService = organizationsService;
        this.clock = clock;
    }

    /** Constructor used by isolated service tests with an explicit Organizations test double. */
    RamService(StorageFactory storageFactory) {
        this(storageFactory, null);
    }

    @PostConstruct
    void initializeStorage() {
        shares = storageFactory.create("ram", "ram-resource-shares.json",
                new TypeReference<Map<String, ResourceShare>>() {});
        settings = storageFactory.create("ram", "ram-settings.json",
                new TypeReference<Map<String, Boolean>>() {});
        invitations = storageFactory.create("ram", "ram-resource-share-invitations.json",
                new TypeReference<Map<String, ResourceShareInvitation>>() {});
    }

    public boolean enableSharingWithAwsOrganization() {
        settings.put(ORGANIZATION_SHARING_KEY, true);
        return true;
    }

    public boolean enableSharingWithAwsOrganization(String callerAccountId) {
        if (settings instanceof AccountAwareStorageBackend<Boolean> accountAware) {
            accountAware.putForAccount(callerAccountId, ORGANIZATION_SHARING_KEY, true);
        } else {
            settings.put(ORGANIZATION_SHARING_KEY, true);
        }
        return true;
    }

    public boolean isSharingWithOrganizationEnabled() {
        return settings.get(ORGANIZATION_SHARING_KEY).orElse(false);
    }

    public boolean isSharingWithOrganizationEnabled(String accountId) {
        if (settings instanceof AccountAwareStorageBackend<Boolean> accountAware) {
            return accountAware.getForAccount(accountId, ORGANIZATION_SHARING_KEY).orElse(false);
        }
        return settings.get(ORGANIZATION_SHARING_KEY).orElse(false);
    }

    public ResourceShare createResourceShare(String name, List<String> principals,
                                             List<String> resourceArns, boolean allowExternalPrincipals,
                                             String region, String owningAccountId) {
        return createResourceShare(name, principals, resourceArns, allowExternalPrincipals, region, owningAccountId,
                Map.of());
    }

    /** Creates the share with the tags the request carries, as AWS stores them with the share. */
    public ResourceShare createResourceShare(String name, List<String> principals,
                                             List<String> resourceArns, boolean allowExternalPrincipals,
                                             String region, String owningAccountId, Map<String, String> tags) {
        String arn = AwsArnUtils.Arn.of("ram", region, owningAccountId, "resource-share/" + UUID.randomUUID()).toString();
        ResourceShare share = new ResourceShare(
                arn, name, owningAccountId, principals, resourceArns, allowExternalPrincipals).withTags(tags);
        ResourceShare stored = putForOwner(share);
        inviteAccountPrincipals(stored, principals);
        return stored;
    }

    /** The unfiltered read: every share in {@code region} visible to the caller under {@code resourceOwner}. */
    public List<ResourceShare> getResourceShares(String callerAccountId, String resourceOwner, String region) {
        return getResourceShares(callerAccountId, resourceOwner, null, List.of(), null, region);
    }

    /**
     * @param resourceOwner {@code SELF} (shares the caller owns) or {@code OTHER-ACCOUNTS}
     *                      (shares other accounts made visible to the caller)
     * @param name exact share name to match, or null for any
     * @param resourceShareArns share ARNs to restrict the result to, or empty for any
     * @param resourceShareStatus one {@code ResourceShareStatus} value to match, or null for any
     * @param region the request's region: a resource share is a regional resource
     */
    public List<ResourceShare> getResourceShares(String callerAccountId, String resourceOwner,
                                                 String name, List<String> resourceShareArns,
                                                 String resourceShareStatus, String region) {
        requireResourceOwner(resourceOwner);
        requireResourceShareStatus(resourceShareStatus);
        List<ResourceShare> result = new ArrayList<>();
        for (ResourceShare share : sharesIn(region)) {
            if (!isVisible(share, callerAccountId, resourceOwner)) {
                continue;
            }
            if (name != null && !name.equals(share.getName())) {
                continue;
            }
            if (!resourceShareArns.isEmpty() && !resourceShareArns.contains(share.getResourceShareArn())) {
                continue;
            }
            if (resourceShareStatus != null && !resourceShareStatus.equals(share.getStatus())) {
                continue;
            }
            result.add(share);
        }
        return result;
    }

    public PaginatedResult<ResourceShare> getResourceSharesPage(String callerAccountId, String resourceOwner,
                                                                 String name, List<String> resourceShareArns,
                                                                 String resourceShareStatus, String region,
                                                                 Integer maxResults, String nextToken) {
        return paginateRamResults(
                () -> getResourceShares(callerAccountId, resourceOwner, name,
                        resourceShareArns, resourceShareStatus, region),
                ResourceShare::getResourceShareArn, maxResults, nextToken,
                () -> "ram-resource-shares|" + callerAccountId + "|" + region + "|" + resourceOwner
                        + "|" + (name == null ? "~" : Base64Url.encode(name)) + "|" + resourceShareStatus + "|"
                        + resourceShareArns.stream().distinct().sorted().map(Base64Url::encode).toList());
    }

    /**
     * @param resourceShareArns restrict to invitations for these shares, or empty for any
     * @param resourceShareInvitationArns restrict to these invitation ARNs, or empty for any
     */
    public List<ResourceShareInvitation> getResourceShareInvitations(String callerAccountId,
                                                                      List<String> resourceShareArns,
                                                                      List<String> resourceShareInvitationArns,
                                                                      String region) {
        requireValidArns(resourceShareArns);
        requireValidArns(resourceShareInvitationArns);
        List<ResourceShareInvitation> result = new ArrayList<>();
        for (ResourceShareInvitation invitation : allInvitations()) {
            // "Retrieves details about invitations that you have received": receiver only,
            // not the sender (verified against the API reference; unlike GetResourceShares,
            // there is no SELF/OTHER-ACCOUNTS style toggle here).
            if (!callerAccountId.equals(invitation.receiverAccountId())
                    || !region.equals(extractRegion(invitation.resourceShareArn()))) {
                continue;
            }
            if (!resourceShareArns.isEmpty() && !resourceShareArns.contains(invitation.resourceShareArn())) {
                continue;
            }
            if (!resourceShareInvitationArns.isEmpty()
                    && !resourceShareInvitationArns.contains(invitation.resourceShareInvitationArn())) {
                continue;
            }
            result.add(invitation);
        }
        return result;
    }

    /** Both GetResourceShareInvitations and Accept/RejectResourceShareInvitation model this. */
    private static void requireValidArns(List<String> arns) {
        for (String arn : arns) {
            if (!isValidArn(arn)) {
                throw new AwsException("MalformedArnException",
                        "The specified Amazon Resource Name (ARN) has a format that isn't valid: " + arn, 400);
            }
        }
    }

    private static boolean isValidArn(String arn) {
        try {
            AwsArnUtils.parse(arn);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public ResourceShareInvitation acceptResourceShareInvitation(String resourceShareInvitationArn,
                                                                  String callerAccountId, String region) {
        return resolveInvitation(resourceShareInvitationArn, callerAccountId, region, "ACCEPTED");
    }

    public ResourceShareInvitation rejectResourceShareInvitation(String resourceShareInvitationArn,
                                                                  String callerAccountId, String region) {
        return resolveInvitation(resourceShareInvitationArn, callerAccountId, region, "REJECTED");
    }

    private ResourceShareInvitation resolveInvitation(String resourceShareInvitationArn,
                                                       String callerAccountId, String region, String newStatus) {
        if (!isValidArn(resourceShareInvitationArn)) {
            throw new AwsException("MalformedArnException",
                    "The specified Amazon Resource Name (ARN) has a format that isn't valid: "
                            + resourceShareInvitationArn, 400);
        }
        // Serializes the status check against the write: two concurrent Accept calls on the
        // same invitation must not both observe PENDING and both succeed.
        synchronized (this) {
            // An invitation, like its share, is answered in its own region only.
            ResourceShareInvitation invitation = allInvitations().stream()
                    .filter(i -> i.resourceShareInvitationArn().equals(resourceShareInvitationArn))
                    .filter(i -> region.equals(extractRegion(i.resourceShareArn())))
                    .findFirst()
                    .orElseThrow(() -> new AwsException("ResourceShareInvitationArnNotFoundException",
                            "ResourceShareInvitation " + resourceShareInvitationArn + " does not exist.", 400));
            // Only the invited account can act on its own invitation: the sender polls it via
            // GetResourceShareInvitations but does not get to accept or reject on the receiver's
            // behalf.
            if (!callerAccountId.equals(invitation.receiverAccountId())) {
                throw new AwsException("OperationNotPermittedException",
                        "You do not have permission to accept or reject this invitation.", 400);
            }
            if ("ACCEPTED".equals(invitation.status())) {
                throw new AwsException("ResourceShareInvitationAlreadyAcceptedException",
                        "ResourceShareInvitation " + resourceShareInvitationArn + " has already been accepted.", 400);
            }
            if ("REJECTED".equals(invitation.status())) {
                throw new AwsException("ResourceShareInvitationAlreadyRejectedException",
                        "ResourceShareInvitation " + resourceShareInvitationArn + " has already been rejected.", 400);
            }
            ResourceShareInvitation updated = invitation.withStatus(newStatus);
            putInvitation(updated);
            return updated;
        }
    }

    /**
     * An organization/OU principal (not a bare account id) never gets one: real AWS only
     * invites account principals. Once the management account of the share owner's
     * organization has enabled organization sharing (matching
     * {@link #enableSharingWithAwsOrganization()}), an account principal in that same
     * organization is auto-accepted too; an account outside it still gets an invitation. A principal already
     * PENDING or ACCEPTED on this share is skipped so re-associating it is a no-op; one that
     * was REJECTED gets invited again, same as real AWS re-sharing after a rejection.
     */
    private void inviteAccountPrincipals(ResourceShare share, List<String> principals) {
        Organization sharingOrganization = organizationSharingWith(share.getOwningAccountId());
        // Serializes the live-invitation check against the insert: two concurrent
        // AssociateResourceShare calls for the same principal must not both observe "no
        // live invitation" and both create one.
        synchronized (this) {
            for (String principal : principals) {
                if (!ACCOUNT_ID_PRINCIPAL.matcher(principal).matches()) {
                    continue;
                }
                // Organization sharing only covers accounts of the owner's organization: an
                // external account still gets an invitation.
                if (isMemberOf(sharingOrganization, principal)) {
                    continue;
                }
                boolean live = allInvitations().stream()
                        .anyMatch(i -> i.resourceShareArn().equals(share.getResourceShareArn())
                                && i.receiverAccountId().equals(principal)
                                && !"REJECTED".equals(i.status()));
                if (live) {
                    continue;
                }
                String region = extractRegion(share.getResourceShareArn());
                String arn = AwsArnUtils.Arn.of("ram", region, share.getOwningAccountId(),
                        "resource-share-invitation/" + UUID.randomUUID()).toString();
                putInvitation(new ResourceShareInvitation(arn, share.getResourceShareArn(), share.getName(),
                        share.getOwningAccountId(), principal, Instant.now(), "PENDING"));
            }
        }
    }

    /** {@code arn:aws:ram:<region>:<account>:resource-share/<id>} → {@code <region>}. */
    private static String extractRegion(String resourceShareArn) {
        return AwsArnUtils.regionOrDefault(resourceShareArn, "");
    }

    private void putInvitation(ResourceShareInvitation invitation) {
        if (invitations instanceof AccountAwareStorageBackend<ResourceShareInvitation> accountAware) {
            accountAware.putForAccount(invitation.receiverAccountId(),
                    invitation.resourceShareInvitationArn(), invitation);
            return;
        }
        invitations.put(invitation.resourceShareInvitationArn(), invitation);
    }

    @Override
    public String namespace() {
        return "ram";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * An invitation another account sent the caller, which it accepts or rejects there, or a share another account
     * owns, which RAM finds by its ARN in that account and never as the caller's: whether the caller may see it is
     * for the handler to answer after the check. Each is read by its key alone, nothing scanned.
     */
    @Override
    public boolean reachedInItsAccount(String arn, String accountId) {
        String owner = AwsArnUtils.isArn(arn) ? AwsArnUtils.parse(arn).accountId() : "";
        if (owner.isEmpty()) {
            return false;
        }
        // An invitation is stored under the account it was sent to, a share under the one that owns it.
        Optional<ResourceShareInvitation> invitation =
                invitations instanceof AccountAwareStorageBackend<ResourceShareInvitation> accountAware
                        ? accountAware.getForAccount(accountId, arn) : invitations.get(arn);
        if (invitation.filter(sent -> accountId.equals(sent.receiverAccountId())).isPresent()) {
            return true;
        }
        Optional<ResourceShare> share = shares instanceof AccountAwareStorageBackend<ResourceShare> accountAware
                ? accountAware.getForAccount(owner, arn) : shares.get(arn);
        return share.filter(shared -> !"DELETED".equals(shared.getStatus())).isPresent();
    }

    /**
     * The resource share or invitation {@code arn} names, as the handler acting on it for the caller finds it, read in
     * place: a share in the account that owns it, which the ARN names, when the caller may see it as GetResourceShares
     * shows it, and an invitation the caller received, which is kept in its own account, of a share in the ARN's
     * Region. Empty for any other ARN, so a decision never turns on a resource RAM hides from the caller.
     */
    @Override
    public Optional<Object> heldRecord(String arn) {
        if (!isValidArn(arn) || !(shares instanceof AccountAwareStorageBackend<ResourceShare> aware)) {
            return Optional.empty();
        }
        String caller = aware.accountId();
        if (isResourceShareArn(arn)) {
            return AccountAwareStorageBackend.readInAccount(shares, AwsArnUtils.parse(arn).accountId(), arn)
                    .filter(share -> isVisible(share, caller, "SELF") || isVisible(share, caller, "OTHER-ACCOUNTS"))
                    .<Object>map(share -> share);
        }
        String region = AwsArnUtils.parse(arn).region();
        return AccountAwareStorageBackend.readInAccount(invitations, caller, arn)
                .filter(invitation -> caller.equals(invitation.receiverAccountId()))
                .filter(invitation -> region.equals(extractRegion(invitation.resourceShareArn())))
                .<Object>map(invitation -> invitation);
    }

    /**
     * The tags held on the resource share stored under {@code arn}, in the account that owns it, which the ARN names,
     * read in place, when the caller may see that share as GetResourceShares shows it: one it owns, or one another
     * account made visible to it. Shares are kept by their whole ARN, so the ARN is matched whole. Empty for an ARN
     * naming no share or one the caller cannot see, so a decision never turns on a share RAM hides from it.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!isResourceShareArn(arn) || !(shares instanceof AccountAwareStorageBackend<ResourceShare> aware)) {
            return Map.of();
        }
        String caller = aware.accountId();
        Map<String, String> held = new LinkedHashMap<>();
        AccountAwareStorageBackend.readInAccount(shares, AwsArnUtils.parse(arn).accountId(), arn)
                .filter(share -> isVisible(share, caller, "SELF") || isVisible(share, caller, "OTHER-ACCOUNTS"))
                .map(ResourceShare::getTags)
                .ifPresent(tags -> tags.forEach((key, value) -> {
                    if (key != null && value != null) {
                        held.put(key, value);
                    }
                }));
        return held;
    }

    private List<ResourceShareInvitation> allInvitations() {
        if (invitations instanceof AccountAwareStorageBackend<ResourceShareInvitation> accountAware) {
            return accountAware.scanAllAccounts();
        }
        return invitations.scan(key -> true);
    }

    public List<SharedResource> listResources(String callerAccountId, String resourceOwner,
                                              List<String> resourceShareArns, String region) {
        requireResourceOwner(resourceOwner);
        List<SharedResource> result = new ArrayList<>();
        for (ResourceShare share : sharesIn(region)) {
            if (!isConsumableShare(share, callerAccountId, resourceOwner, resourceShareArns)) {
                continue;
            }
            for (String resourceArn : share.getResourceArns()) {
                result.add(new SharedResource(resourceArn, ramResourceType(resourceArn),
                        share.getResourceShareArn(), "AVAILABLE"));
            }
        }
        return result;
    }

    /**
     * Whether an accepted share makes {@code resourceArn} usable by {@code accountId}. ListResources
     * intentionally reports a pending share as AVAILABLE so the receiver can discover what it was
     * offered; a consuming service must not treat that as authorization. Organization/OU shares
     * auto-accept without an invitation, so they are accepted as soon as they are visible.
     */
    public boolean isResourceSharedWithAccount(String resourceArn, String accountId, String region) {
        String resourceOwnerAccount;
        try {
            resourceOwnerAccount = AwsArnUtils.parse(resourceArn).accountId();
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (resourceOwnerAccount.isBlank()) {
            return false;
        }
        for (ResourceShare share : sharesIn(region)) {
            if ("DELETED".equals(share.getStatus())
                    || !share.getResourceArns().contains(resourceArn)
                    // A share can only grant access to a resource its owner actually owns. RAM
                    // accepts caller-supplied ARNs without resolving them, so this is the check
                    // that stops a forged share from authorizing another account's resource.
                    || !share.getOwningAccountId().equals(resourceOwnerAccount)
                    || share.getOwningAccountId().equals(accountId)
                    || !isVisible(share, accountId, "OTHER-ACCOUNTS")) {
                continue;
            }
            for (String principal : share.getPrincipals()) {
                if (isAcceptedPrincipal(share, principal, accountId)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isAcceptedPrincipal(ResourceShare share, String principal, String accountId) {
        if (!ACCOUNT_ID_PRINCIPAL.matcher(principal).matches()) {
            // An organization/OU principal was auto-accepted; isVisible already proved the caller
            // belongs to it.
            return isOrganizationPrincipalVisible(principal, accountId);
        }
        if (!principal.equals(accountId)) {
            return false;
        }
        boolean accepted = allInvitations().stream()
                .anyMatch(invitation -> invitation.resourceShareArn().equals(share.getResourceShareArn())
                        && invitation.receiverAccountId().equals(accountId)
                        && "ACCEPTED".equals(invitation.status()));
        return accepted || isMemberOf(organizationSharingWith(share.getOwningAccountId()), accountId);
    }

    public synchronized ResourceShare deleteResourceShare(String resourceShareArn, String callerAccountId,
                                                          String region) {
        return putForOwner(
                requireOwnedShare(resourceShareArn, callerAccountId, region).withStatus("DELETED"));
    }

    public synchronized ResourceShare updateResourceShare(String resourceShareArn, String name,
                                                          Boolean allowExternalPrincipals, String callerAccountId,
                                                          String region) {
        ResourceShare share = requireOwnedShare(resourceShareArn, callerAccountId, region);
        if (name != null) {
            share = share.withName(name);
        }
        if (allowExternalPrincipals != null) {
            share = share.withAllowExternalPrincipals(allowExternalPrincipals);
        }
        return putForOwner(share);
    }

    public ResourceShare associateResourceShare(String resourceShareArn, List<String> resourceArns,
                                                List<String> principals, String callerAccountId, String region) {
        // The read, the merged write, and the resulting invitation creation must all happen as
        // one operation: two concurrent associates for different principals on the same share
        // must not each read the pre-update share and overwrite each other's addition, which
        // would also leave an invitation on record for a principal the stored share lost.
        synchronized (this) {
            ResourceShare share = requireOwnedShare(resourceShareArn, callerAccountId, region);
            ResourceShare updated = share.withPrincipalsAndResources(
                    mergeDistinct(share.getPrincipals(), principals),
                    mergeDistinct(share.getResourceArns(), resourceArns));
            ResourceShare stored = putForOwner(updated);
            // Only newly-added principals: re-associating one already on the share (or one that
            // already has a live invitation) must not spawn a second invitation.
            inviteAccountPrincipals(stored, withoutAll(principals, share.getPrincipals()));
            return stored;
        }
    }

    public synchronized ResourceShare disassociateResourceShare(String resourceShareArn,
                                                                 List<String> resourceArns, List<String> principals,
                                                                 String callerAccountId, String region) {
        ResourceShare share = requireOwnedShare(resourceShareArn, callerAccountId, region);
        ResourceShare updated = share.withPrincipalsAndResources(
                withoutAll(share.getPrincipals(), principals),
                withoutAll(share.getResourceArns(), resourceArns));
        return putForOwner(updated);
    }

    /**
     * @param resourceOwner {@code SELF} or {@code OTHER-ACCOUNTS}, same visibility rule as
     *                      {@link #getResourceShares}
     */
    public List<PrincipalAssociation> listPrincipals(String callerAccountId, String resourceOwner,
                                                      List<String> resourceShareArns, String region) {
        requireResourceOwner(resourceOwner);
        List<PrincipalAssociation> result = new ArrayList<>();
        for (ResourceShare share : sharesIn(region)) {
            if (!isConsumableShare(share, callerAccountId, resourceOwner, resourceShareArns)) {
                continue;
            }
            for (String principal : share.getPrincipals()) {
                result.add(new PrincipalAssociation(principal, share.getResourceShareArn(),
                        share.getCreationTime(), share.getLastUpdatedTime(), false));
            }
        }
        return result;
    }

    public PaginatedResult<ResourceShareAssociation> getResourceShareAssociations(
            String callerAccountId, String region, String associationType, String associationStatus,
            List<String> resourceShareArns, String resourceArn, String principal,
            Integer maxResults, String nextToken) {
        if (associationType == null || !ASSOCIATION_TYPES.contains(associationType)) {
            throw new AwsException("InvalidParameterException", "associationType must be one of "
                    + ASSOCIATION_TYPES + ".", 400);
        }
        if (associationStatus != null && !ASSOCIATION_STATUSES.contains(associationStatus)) {
            throw new AwsException("InvalidParameterException", "associationStatus must be one of "
                    + ASSOCIATION_STATUSES + ".", 400);
        }
        if (("RESOURCE".equals(associationType) && principal != null)
                || ("PRINCIPAL".equals(associationType) && resourceArn != null)) {
            throw new AwsException("InvalidParameterException",
                    "The entity filter is not valid for this associationType.", 400);
        }
        requireValidArns(resourceShareArns);
        if (resourceArn != null && !isValidArn(resourceArn)) {
            throw new AwsException("MalformedArnException", "Invalid resourceArn: " + resourceArn, 400);
        }
        return paginateRamResults(() -> {
            List<ResourceShareAssociation> associations = new ArrayList<>();
            if (associationStatus == null || "ASSOCIATED".equals(associationStatus)) {
                for (ResourceShare share : sharesIn(region)) {
                    if (!isConsumableShare(share, callerAccountId, "SELF", resourceShareArns)) {
                        continue;
                    }
                    if ("RESOURCE".equals(associationType)) {
                        for (String entity : new LinkedHashSet<>(share.getResourceArns())) {
                            if (resourceArn == null || resourceArn.equals(entity)) {
                                associations.add(association(share, entity, "RESOURCE"));
                            }
                        }
                    } else if ("PRINCIPAL".equals(associationType)) {
                        for (String entity : new LinkedHashSet<>(share.getPrincipals())) {
                            if (principal == null || principal.equals(entity)) {
                                associations.add(association(share, entity, "PRINCIPAL"));
                            }
                        }
                    }
                }
            }
            return associations;
        },
                association -> association.resourceShareArn() + "\u0000" + association.associatedEntity(),
                maxResults, nextToken,
                () -> "ram-associations|" + callerAccountId + "|" + region + "|" + associationType
                        + "|" + associationStatus + "|" + resourceShareArns.stream().sorted().toList()
                        + "|" + resourceArn + "|" + principal);
    }

    private static <T> PaginatedResult<T> paginateRamResults(Supplier<List<T>> items,
                                                               Function<T, String> cursorOf,
                                                               Integer maxResults, String nextToken,
                                                               Supplier<String> namespace) {
        int limit = Pagination.validatePageSize(maxResults, 100, 500, "InvalidParameterException",
                "maxResults must be between 1 and 500.");
        if (nextToken != null && nextToken.isEmpty()) {
            throw new AwsException("InvalidNextTokenException", "Invalid nextToken.", 400);
        }
        return Pagination.paginate(items.get(), cursorOf,
                limit, nextToken, namespace.get(),
                ignored -> new AwsException("InvalidNextTokenException", "Invalid nextToken.", 400));
    }

    private static ResourceShareAssociation association(ResourceShare share, String entity, String type) {
        return new ResourceShareAssociation(share.getResourceShareArn(), share.getName(), entity, type,
                share.getCreationTime(), share.getLastUpdatedTime());
    }

    /**
     * Floci has no explicit permission model: every resource type in a share is governed by RAM's
     * default AWS managed permission for that type, so one summary is returned per distinct type.
     * Readable by the owner and by an account the share is visible to, like the other reads.
     */
    public List<SharePermission> listResourceSharePermissions(String resourceShareArn,
                                                              String callerAccountId, String region) {
        if (resourceShareArn == null || resourceShareArn.isBlank()) {
            throw new AwsException("InvalidParameterException", "resourceShareArn is required.", 400);
        }
        if (!isResourceShareArn(resourceShareArn)) {
            throw new AwsException("MalformedArnException",
                    "The specified Amazon Resource Name (ARN) has a format that isn't valid: "
                            + resourceShareArn, 400);
        }
        ResourceShare share = sharesIn(region).stream()
                .filter(candidate -> candidate.getResourceShareArn().equals(resourceShareArn))
                .filter(candidate -> !"DELETED".equals(candidate.getStatus()))
                .filter(candidate -> candidate.getOwningAccountId().equals(callerAccountId)
                        || isVisible(candidate, callerAccountId, "OTHER-ACCOUNTS"))
                .findFirst()
                .orElseThrow(() -> new AwsException("UnknownResourceException",
                        "ResourceShare " + resourceShareArn + " does not exist.", 400));
        String partition = AwsArnUtils.parse(resourceShareArn).partition();
        Map<String, SharePermission> byType = new LinkedHashMap<>();
        for (String resourceArn : share.getResourceArns()) {
            String type = ramResourceType(resourceArn);
            if (type.isEmpty() || byType.containsKey(type)) {
                continue;
            }
            String name = "AWSRAMDefaultPermission" + type.substring(type.indexOf(':') + 1);
            byType.put(type, new SharePermission(
                    AwsArnUtils.Arn.global(partition, "ram", MANAGED_PERMISSION_OWNER,
                            "permission/" + name).toString(),
                    name, type, MANAGED_PERMISSION_TIME, MANAGED_PERMISSION_TIME));
        }
        return List.copyOf(byType.values());
    }

    private static boolean isResourceShareArn(String arn) {
        if (!isValidArn(arn)) {
            return false;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return "ram".equals(parsed.service())
                && parsed.resource().startsWith(RESOURCE_SHARE_PREFIX)
                && parsed.resource().length() > RESOURCE_SHARE_PREFIX.length();
    }

    public synchronized void tagResource(String resourceShareArn, Map<String, String> newTags,
                                         String callerAccountId, String region) {
        ResourceShare share = requireOwnedShare(resourceShareArn, callerAccountId, region);
        Map<String, String> merged = new LinkedHashMap<>(share.getTags());
        merged.putAll(newTags);
        putForOwner(share.withTags(merged));
    }

    public synchronized void untagResource(String resourceShareArn, List<String> tagKeys,
                                           String callerAccountId, String region) {
        ResourceShare share = requireOwnedShare(resourceShareArn, callerAccountId, region);
        Map<String, String> remaining = new LinkedHashMap<>(share.getTags());
        tagKeys.forEach(remaining::remove);
        putForOwner(share.withTags(remaining));
    }

    /**
     * Resolves a share the caller may mutate. A share owned by another account, or in another
     * region than the request's, gets the same UnknownResourceException as one that was never
     * created: AWS resolves a share ARN within the caller's own account and region, so a
     * non-owner must not learn that the ARN exists, let alone be able to rename, retag, or delete
     * it, and a request in one region does not reach a share the listings there do not show.
     */
    private ResourceShare requireOwnedShare(String resourceShareArn, String callerAccountId, String region) {
        return findOwnedShare(resourceShareArn, callerAccountId, region)
                .orElseThrow(() -> new AwsException("UnknownResourceException",
                        "ResourceShare " + resourceShareArn + " does not exist.", 400));
    }

    private Optional<ResourceShare> findOwnedShare(String resourceShareArn, String callerAccountId,
                                                   String region) {
        return sharesIn(region).stream()
                .filter(share -> share.getResourceShareArn().equals(resourceShareArn))
                .filter(share -> share.getOwningAccountId().equals(callerAccountId))
                // DELETED is terminal: the share stays readable via GetResourceShares for the
                // retention window, but mutations resolve it like an ARN that never existed.
                .filter(share -> !"DELETED".equals(share.getStatus()))
                .findFirst();
    }

    private static List<String> mergeDistinct(List<String> existing, List<String> additions) {
        Set<String> merged = new LinkedHashSet<>(existing);
        merged.addAll(additions);
        return List.copyOf(merged);
    }

    private static List<String> withoutAll(List<String> existing, List<String> removals) {
        List<String> remaining = new ArrayList<>(existing);
        remaining.removeAll(removals);
        return List.copyOf(remaining);
    }

    /**
     * The single write seam: every create and every mutation lands here. Existing shares are
     * stamped here so lastUpdatedTime advances without six call sites having to remember to do it;
     * a fresh share keeps its equal creation and last-updated timestamps. The read, timestamp
     * calculation, and write are one critical section so concurrent mutations cannot reuse a stamp.
     * Returns the stored share.
     */
    private synchronized ResourceShare putForOwner(ResourceShare share) {
        String owningAccountId = share.getOwningAccountId();
        Optional<ResourceShare> previous;
        if (shares instanceof AccountAwareStorageBackend<ResourceShare> accountAware) {
            previous = accountAware.getForAccountMigratingLegacy(
                    owningAccountId, share.getResourceShareArn(),
                    candidate -> owningAccountId.equals(candidate.getOwningAccountId()));
        } else {
            previous = shares.get(share.getResourceShareArn());
        }
        ResourceShare stamped = share;
        if (previous.isPresent()) {
            Instant now = clock.instant();
            Instant previousLastUpdated = previous.get().getLastUpdatedTime();
            if (now.toEpochMilli() <= previousLastUpdated.toEpochMilli()) {
                now = Instant.ofEpochMilli(previousLastUpdated.toEpochMilli() + 1);
            }
            stamped = share.withLastUpdatedTime(now);
        }
        if (shares instanceof AccountAwareStorageBackend<ResourceShare> accountAware) {
            accountAware.putForAccount(
                    stamped.getOwningAccountId(), stamped.getResourceShareArn(), stamped);
            return stamped;
        }
        shares.put(stamped.getResourceShareArn(), stamped);
        return stamped;
    }

    /**
     * The shares of one region. A resource share is a regional resource, so the listing operations
     * answer for the request's region only, which also keeps a share out of another partition.
     */
    private List<ResourceShare> sharesIn(String region) {
        return allShares().stream()
                .filter(share -> region.equals(extractRegion(share.getResourceShareArn())))
                .toList();
    }

    private List<ResourceShare> allShares() {
        if (shares instanceof AccountAwareStorageBackend<ResourceShare> accountAware) {
            return accountAware.scanAllAccounts();
        }
        return shares.scan(key -> true);
    }

    /**
     * The model enumerates {@code resourceOwner} as {@code SELF} or {@code OTHER-ACCOUNTS} on every
     * read operation that takes it. The visibility fork below is a two-way branch, so an unmodelled
     * value silently means OTHER-ACCOUNTS: a caller who sent {@code "self"} would be handed every
     * share they do NOT own. AWS answers InvalidParameterException, which all three operations list.
     *
     * <p>It is also a required member, so a null one is rejected rather than defaulted: guessing
     * SELF answers a question the caller never asked, with the caller's own shares.
     */
    /** {@code ResourceShareStatus} is optional on GetResourceShares, but enumerated when sent. */
    private static void requireResourceShareStatus(String resourceShareStatus) {
        if (resourceShareStatus != null && !SHARE_STATUSES.contains(resourceShareStatus)) {
            throw new AwsException("InvalidParameterException",
                    "resourceShareStatus must be one of " + SHARE_STATUSES + ".", 400);
        }
    }

    private static void requireResourceOwner(String resourceOwner) {
        if (resourceOwner == null) {
            throw new AwsException("InvalidParameterException",
                    "resourceOwner is required and must be one of [SELF, OTHER-ACCOUNTS].", 400);
        }
        if (!"SELF".equals(resourceOwner) && !"OTHER-ACCOUNTS".equals(resourceOwner)) {
            throw new AwsException("InvalidParameterException",
                    "resourceOwner must be one of [SELF, OTHER-ACCOUNTS].", 400);
        }
    }

    private boolean isVisible(ResourceShare share, String callerAccountId, String resourceOwner) {
        boolean owned = share.getOwningAccountId().equals(callerAccountId);
        if ("SELF".equals(resourceOwner)) {
            return owned;
        }
        if (owned) {
            return false;
        }
        return share.getPrincipals().stream()
                .anyMatch(principal -> isVisibleToPrincipal(share, principal, callerAccountId));
    }

    private boolean isConsumableShare(ResourceShare share, String callerAccountId,
                                      String resourceOwner, List<String> resourceShareArns) {
        // Deleted shares remain readable through GetResourceShares, but not these contents.
        return isVisible(share, callerAccountId, resourceOwner)
                && !"DELETED".equals(share.getStatus())
                && (resourceShareArns.isEmpty() || resourceShareArns.contains(share.getResourceShareArn()));
    }

    private boolean isVisibleToPrincipal(ResourceShare share, String principal, String callerAccountId) {
        if (ACCOUNT_ID_PRINCIPAL.matcher(principal).matches()) {
            if (!principal.equals(callerAccountId)) {
                return false;
            }
            // A rejected or removed invitation is no longer an authorization to discover the
            // share. PENDING remains visible because RAM exposes the invitation's share metadata
            // before the receiver accepts it.
            boolean hasLiveInvitation = allInvitations().stream()
                    .anyMatch(candidate -> candidate.resourceShareArn().equals(share.getResourceShareArn())
                            && candidate.receiverAccountId().equals(callerAccountId)
                            && ("PENDING".equals(candidate.status())
                            || "ACCEPTED".equals(candidate.status())));
            if (hasLiveInvitation) {
                return true;
            }
            // Organization sharing auto-accepts account principals without persisting an
            // invitation. Restrict that path to the owner's organization, never any organization.
            return isMemberOf(organizationSharingWith(share.getOwningAccountId()), callerAccountId);
        }

        return isOrganizationPrincipalVisible(principal, callerAccountId);
    }

    private boolean isOrganizationPrincipalVisible(String principal, String callerAccountId) {
        if (organizationsService == null) {
            return false;
        }
        String[] arn = principal.split(":", 6);
        // Any published partition: the organization id below is what ties the ARN to the caller's.
        if (arn.length != 6 || AwsPartitions.find(arn[1]).isEmpty() || !"organizations".equals(arn[2])) {
            return false;
        }
        String[] resource = arn[5].split("/");
        if (resource.length < 2) {
            return false;
        }
        Organization organization = findOrganizationForCaller(callerAccountId);
        if (organization == null) {
            return false;
        }
        if (!organization.getId().equals(resource[1])) {
            return false;
        }
        if ("organization".equals(resource[0])) {
            return resource.length == 2;
        }
        if (!"ou".equals(resource[0]) || resource.length != 3) {
            return false;
        }
        try {
            String path = organizationsService.organizationPath(callerAccountId, callerAccountId);
            return List.of(path.split("/")).contains(resource[2]);
        } catch (AwsException e) {
            return false;
        }
    }

    /**
     * The owner's organization when organization sharing covers the owner's shares, else null.
     * Organization sharing is one setting of the whole organization: only its management account
     * can turn it on (EnableSharingWithAwsOrganization), and it then covers the shares of every
     * member. An owner outside any organization shares with no one this way.
     */
    private Organization organizationSharingWith(String ownerAccountId) {
        Organization organization = findOrganizationForCaller(ownerAccountId);
        if (organization == null) {
            return null;
        }
        return isSharingWithOrganizationEnabled(organization.getMasterAccountId()) ? organization : null;
    }

    private boolean isMemberOf(Organization organization, String accountId) {
        if (organization == null) {
            return false;
        }
        Organization accountOrganization = findOrganizationForCaller(accountId);
        return accountOrganization != null && organization.getId().equals(accountOrganization.getId());
    }

    private Organization findOrganizationForCaller(String callerAccountId) {
        if (organizationsService == null) {
            return null;
        }
        try {
            return organizationsService.describeOrganization(callerAccountId);
        } catch (AwsException e) {
            return null;
        }
    }

    /** {@code arn:aws:ec2:...:transit-gateway/tgw-1} → {@code ec2:TransitGateway}. */
    private static String ramResourceType(String resourceArn) {
        if (!AwsArnUtils.isArn(resourceArn)) {
            return "";
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(resourceArn);
        String service = parsed.service();
        String resource = parsed.resource();
        int separator = indexOfTypeSeparator(resource);
        String typeSegment = separator >= 0 ? resource.substring(0, separator) : resource;
        StringBuilder camel = new StringBuilder();
        for (String word : typeSegment.split("-")) {
            if (!word.isEmpty()) {
                camel.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
            }
        }
        return service + ":" + camel;
    }

    /** ARN resources name their type before either a slash ({@code subnet/x}) or a colon ({@code cluster:x}). */
    private static int indexOfTypeSeparator(String resource) {
        int slash = resource.indexOf('/');
        int colon = resource.indexOf(':');
        if (slash < 0) {
            return colon;
        }
        return colon < 0 ? slash : Math.min(slash, colon);
    }
}
