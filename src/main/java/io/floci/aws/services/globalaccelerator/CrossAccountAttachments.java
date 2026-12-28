package io.floci.aws.services.globalaccelerator;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.globalaccelerator.model.AttachmentResource;
import io.floci.aws.services.globalaccelerator.model.CrossAccountAttachment;
import io.floci.core.storage.StorageBackend;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The cross-account attachments of Global Accelerator: which endpoints and address ranges an account lets the
 * accelerators of other accounts use. {@link GlobalAcceleratorService} calls it under its own lock.
 */
final class CrossAccountAttachments {

    static final String RESOURCE_PREFIX = "attachment/";

    private static final int MAX_PRINCIPALS = 10;
    private static final int MAX_RESOURCES = 500;
    private static final Pattern RESOURCE =
            Pattern.compile(RESOURCE_PREFIX + "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    private final StorageBackend<String, CrossAccountAttachment> attachments;
    private final RegionResolver regionResolver;

    CrossAccountAttachments(StorageFactory storageFactory, RegionResolver regionResolver) {
        this.attachments = storageFactory.create("globalaccelerator", "globalaccelerator-attachments.json",
                new TypeReference<Map<String, CrossAccountAttachment>>() {});
        this.regionResolver = regionResolver;
    }

    /** Where the attachments are kept, for the service to read their tags by. */
    StorageBackend<String, CrossAccountAttachment> store() {
        return attachments;
    }

    /** A resource an attachment shares, as {@code ListCrossAccountResources} pairs them. */
    record SharedResource(String attachmentArn, AttachmentResource resource) {

        /** The pair's place in a listing, short enough for the 255 characters of a token. */
        private String cursor() {
            return Digests.sha256Hex(attachmentArn + " " + resource.endpointId() + " " + resource.cidr());
        }
    }

    /** The attachment a request with {@code token} already created, unless it was deleted since. */
    Optional<CrossAccountAttachment> createdWith(String token) {
        return attachments.get(arnFor(token));
    }

    CrossAccountAttachment create(String token, String name, List<String> principals,
                                  List<AttachmentResource> resources) {
        long now = Instant.now().getEpochSecond();
        String arn = arnFor(token);
        return store(new CrossAccountAttachment(arn, name, changed(List.of(), List.of(), principals),
                changedResources(List.of(), List.of(), resources), now, now));
    }

    /** The ARN of the attachment {@code token} creates: the same token of an account always gives the same one. */
    private String arnFor(String token) {
        UUID id = UUID.nameUUIDFromBytes((regionResolver.getPartition() + ":" + regionResolver.getAccountId() + ":"
                + token).getBytes(StandardCharsets.UTF_8));
        return regionResolver.buildArn("globalaccelerator", "", RESOURCE_PREFIX + id);
    }

    CrossAccountAttachment describe(String arn) {
        requireAttachmentArn(arn);
        return attachments.get(arn).orElseThrow(() -> notFound(arn));
    }

    CrossAccountAttachment update(String arn, String name, List<String> addPrincipals, List<String> removePrincipals,
                                  List<AttachmentResource> addResources, List<AttachmentResource> removeResources) {
        CrossAccountAttachment current = describe(arn);
        return store(new CrossAccountAttachment(arn, name == null ? current.name() : name,
                changed(current.principals(), removePrincipals, addPrincipals),
                changedResources(current.resources(), removeResources, addResources),
                Instant.now().getEpochSecond(), current.createdTime()));
    }

    void delete(String arn) {
        attachments.delete(arn);
    }

    PaginatedResult<CrossAccountAttachment> list(Integer maxResults, String nextToken) {
        return page(attachments.scan(key -> true), CrossAccountAttachment::attachmentArn, maxResults, nextToken,
                "ListCrossAccountAttachments");
    }

    /**
     * The resources {@code owner} shares with the caller, or every resource it shares when the owner itself asks.
     *
     * @param acceleratorArn the accelerator that would use them, or null for any of the caller's
     */
    PaginatedResult<SharedResource> listResources(String owner, String acceleratorArn, Integer maxResults,
                                                  String nextToken) {
        boolean isOwner = owner.equals(regionResolver.getAccountId());
        List<SharedResource> shared = AccountAwareStorageBackend.readAllInAccount(attachments, owner,
                        this::inPartition).stream()
                .filter(attachment -> isOwner || reachesCaller(attachment, acceleratorArn))
                .flatMap(attachment -> attachment.resources().stream()
                        .map(resource -> new SharedResource(attachment.attachmentArn(), resource)))
                .toList();
        return page(shared, SharedResource::cursor, maxResults, nextToken,
                "ListCrossAccountResources:" + Digests.sha256Hex(owner + ":" + acceleratorArn).substring(0, 16));
    }

    /** The accounts with an attachment that names the caller's account or one of its accelerators. */
    List<String> listOwners() {
        return AccountAwareStorageBackend.entriesOnceInEveryAccount(attachments,
                        regionResolver.getDefaultAccountId(), this::inPartition).stream()
                .filter(entry -> reachesCaller(entry.value(), null))
                .map(AccountAwareStorageBackend.AccountEntry::accountId)
                .distinct().sorted().toList();
    }

    /** Refuses an endpoint another account owns unless {@code attachmentArn} lets the accelerator use it. */
    void requirePermitted(String attachmentArn, String acceleratorArn, String endpointId) {
        String account = regionResolver.getAccountId();
        if (attachmentArn == null) {
            String owner = accountOf(endpointId);
            if (owner != null && !owner.equals(account)) {
                throw denied("Endpoint " + endpointId + " belongs to another account and needs the ARN of a "
                        + "cross-account attachment.");
            }
            return;
        }
        requireAttachmentArn(attachmentArn);
        AccountAwareStorageBackend.readInAccount(attachments, accountOf(attachmentArn), attachmentArn)
                .filter(attachment -> inPartition(attachment.attachmentArn()))
                .filter(attachment -> attachment.permits(account, acceleratorArn, endpointId))
                .orElseThrow(() -> denied("Attachment " + attachmentArn + " does not let accelerator "
                        + acceleratorArn + " use endpoint " + endpointId + "."));
    }

    /**
     * Whether {@code before}, as it was until this change, was all that let an accelerator have an endpoint. An
     * endpoint another attachment of the same account still permits stays.
     */
    boolean isRevoked(CrossAccountAttachment before, String account, String acceleratorArn, String endpointId) {
        return before.permits(account, acceleratorArn, endpointId)
                && AccountAwareStorageBackend.readAllInAccount(attachments, accountOf(before.attachmentArn()),
                        this::inPartition).stream()
                .noneMatch(attachment -> attachment.permits(account, acceleratorArn, endpointId));
    }

    private CrossAccountAttachment store(CrossAccountAttachment attachment) {
        attachments.put(attachment.attachmentArn(), attachment);
        return attachment;
    }

    private List<String> changed(List<String> current, List<String> removed, List<String> added) {
        String owner = regionResolver.getAccountId();
        for (String principal : added) {
            String account = accountOfPrincipal(principal);
            if (owner.equals(account)) {
                throw invalid("Principal list must include only principals from other accounts, not the attachment "
                        + "owner's account. The following principal is from the attachment owner's account: "
                        + principal);
            }
            if (account == null || AwsArnUtils.looksLikeArn(principal)
                    && !(isAccelerator(principal) && inPartition(principal))) {
                throw invalid("Principal " + principal + " is neither an account ID nor the ARN of an accelerator.");
            }
        }
        List<String> principals = Stream.concat(
                current.stream().filter(principal -> !removed.contains(principal)), added.stream())
                .distinct().toList();
        requireAtMost(principals.size(), MAX_PRINCIPALS, "principals");
        return principals;
    }

    private List<AttachmentResource> changedResources(List<AttachmentResource> current,
                                                      List<AttachmentResource> removed,
                                                      List<AttachmentResource> added) {
        List<AttachmentResource> resources = new ArrayList<>(current);
        resources.removeIf(resource -> removed.stream().anyMatch(resource::sameAs));
        for (AttachmentResource resource : added) {
            requireOwnResource(resource);
            resources.removeIf(resource::sameAs);
            resources.add(resource);
        }
        requireAtMost(resources.size(), MAX_RESOURCES, "resources");
        return List.copyOf(resources);
    }

    private void requireOwnResource(AttachmentResource resource) {
        if ((resource.endpointId() == null) == (resource.cidr() == null)) {
            throw invalid("A resource is either an EndpointId or a Cidr.");
        }
        if (resource.endpointId() != null
                && !(regionResolver.getAccountId().equals(accountOf(resource.endpointId()))
                        && inPartition(resource.endpointId()))) {
            throw invalid("EndpointId " + resource.endpointId() + " is not the ARN of a resource of the attachment "
                    + "owner's account.");
        }
    }

    private boolean reachesCaller(CrossAccountAttachment attachment, String acceleratorArn) {
        String account = regionResolver.getAccountId();
        return acceleratorArn != null ? attachment.admits(account, acceleratorArn)
                : attachment.principals().stream()
                        .anyMatch(principal -> account.equals(accountOfPrincipal(principal)));
    }

    /** Whether {@code arn} is in the partition of the request: account IDs are only told apart within one. */
    private boolean inPartition(String arn) {
        return AwsArnUtils.parse(arn).partition().equals(regionResolver.getPartition());
    }

    /** The account a principal is or, when it is an accelerator's ARN, belongs to. */
    private static String accountOfPrincipal(String principal) {
        return AwsArnUtils.looksLikeArn(principal) ? accountOf(principal) : principal;
    }

    private <T> PaginatedResult<T> page(List<T> items, Function<T, String> cursor,
                                        Integer maxResults, String nextToken, String operation) {
        return Pagination.paginate(items, cursor, GlobalAcceleratorService.pageSize(maxResults), nextToken,
                operation + ":" + regionResolver.getPartition() + ":" + regionResolver.getAccountId(),
                GlobalAcceleratorService::invalidNextToken);
    }

    /** The account {@code arn} names, or null when it is no ARN or names none. */
    private static String accountOf(String arn) {
        if (!AwsArnUtils.looksLikeArn(arn)) {
            return null;
        }
        try {
            String account = AwsArnUtils.parse(arn).accountId();
            return account == null || account.isEmpty() ? null : account;
        } catch (IllegalArgumentException ignored) {
            // Too few fields to name an account.
            return null;
        }
    }

    private static boolean isAccelerator(String arn) {
        return AwsArnUtils.isArnFor(arn, "globalaccelerator")
                && AwsArnUtils.parse(arn).resource().matches("accelerator/[^/]+");
    }

    private static void requireAttachmentArn(String arn) {
        if (accountOf(arn) == null || !AwsArnUtils.isArnFor(arn, "globalaccelerator")
                || !RESOURCE.matcher(AwsArnUtils.parse(arn).resource()).matches()) {
            throw invalid("Invalid Attachment Arn " + arn);
        }
    }

    private static void requireAtMost(int size, int max, String what) {
        if (size > max) {
            throw new AwsException("LimitExceededException",
                    "A cross-account attachment can have at most " + max + " " + what + ".", 400);
        }
    }

    private static AwsException notFound(String arn) {
        return new AwsException("AttachmentNotFoundException", "Attachment " + arn + " not found", 400);
    }

    private static AwsException denied(String message) {
        return new AwsException("AccessDeniedException", message, 400);
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidArgumentException", message, 400);
    }
}
