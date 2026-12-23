package io.floci.aws.services.s3;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.Unremovable;
import jakarta.enterprise.context.RequestScoped;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The deletions a bucket ACL's grant admitted in an API request on the caller's account owning the object
 * ({@link IamAuthorizedActions#aclAdmitsOwnersOnly}), where nothing else the bucket holds allowed them, kept so that
 * the delete, under the bucket monitor that writes hold, removes the object only while the grant still admits it:
 * another request writing over the object between the check and the delete leaves what it wrote standing. Work that
 * is no API request ({@link RequestContext#isApiRequest}) keeps none. Looked up rather than injected, as
 * {@code KmsAliasReads} is, so the application-scoped {@link S3Service} and its non-CDI constructions share one path,
 * and kept although no bean injects it.
 */
@RequestScoped
@Unremovable
public class S3OwnerOnlyDeletions {

    /** A deletion of the object under {@code key}, as {@code action}, that the grant admitted {@code accountId}. */
    record Deletion(String bucketName, String key, String action, String accountId) {
    }

    private final Set<Deletion> deletions = ConcurrentHashMap.newKeySet();

    /** Records that the grant admitted {@code deletion} in the API request being served; nothing outside one. */
    static void admitted(Deletion deletion) {
        inScope().ifPresent(served -> served.add(deletion));
    }

    /** The deletions of the object under {@code key} that the grant admitted in the API request being served. */
    static List<Deletion> admitted(String bucketName, String key) {
        return inScope().map(served -> served.of(bucketName, key)).orElse(List.of());
    }

    // Called on the bean's client proxy, which hands a method call, never a field, to the request's own instance.
    void add(Deletion deletion) {
        deletions.add(deletion);
    }

    List<Deletion> of(String bucketName, String key) {
        return deletions.stream()
                .filter(deletion -> deletion.bucketName().equals(bucketName) && deletion.key().equals(key))
                .toList();
    }

    private static Optional<S3OwnerOnlyDeletions> inScope() {
        ArcContainer container = Arc.container();
        if (container == null || !container.isRunning() || !container.requestContext().isActive()
                || !container.instance(RequestContext.class).get().isApiRequest()) {
            return Optional.empty();
        }
        return Optional.of(container.instance(S3OwnerOnlyDeletions.class).get());
    }
}
