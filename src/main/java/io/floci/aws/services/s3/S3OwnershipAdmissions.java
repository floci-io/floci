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
 * The requests a bucket ACL's grant admitted in an API request on who owns the object stored under a key, where
 * nothing else the bucket holds allowed them: a deletion it admits the object's owners only
 * ({@link IamAuthorizedActions#aclAdmitsOwnersOnly}), and a write it admits on a key that holds no object or one the
 * caller owns ({@link IamAuthorizedActions#aclAdmitsNewObjectsOnly}). They are kept so that the delete or the store,
 * under the bucket monitor that writes hold, goes ahead only while the grant still admits them: another request
 * writing the object between the check and the change keeps what it wrote. Work that is no API request
 * ({@link RequestContext#isApiRequest}) keeps none. Looked up rather than injected, as {@code KmsAliasReads} is, so
 * the application-scoped {@link S3Service} and its non-CDI constructions share one path, and kept although no bean
 * injects it.
 */
@RequestScoped
@Unremovable
public class S3OwnershipAdmissions {

    /**
     * A request on the object under {@code key}, as {@code action}, that the grant admitted {@code accountId}, or an
     * anonymous caller where it is null.
     */
    record Admission(String bucketName, String key, String action, String accountId) {
    }

    private final Set<Admission> admissions = ConcurrentHashMap.newKeySet();

    /** Records that the grant admitted {@code admission} in the API request being served; nothing outside one. */
    static void admitted(Admission admission) {
        inScope().ifPresent(served -> served.add(admission));
    }

    /** The requests on the object under {@code key} that the grant admitted in the API request being served. */
    static List<Admission> admitted(String bucketName, String key) {
        return inScope().map(served -> served.of(bucketName, key)).orElse(List.of());
    }

    // Called on the bean's client proxy, which hands a method call, never a field, to the request's own instance.
    void add(Admission admission) {
        admissions.add(admission);
    }

    List<Admission> of(String bucketName, String key) {
        return admissions.stream()
                .filter(admission -> admission.bucketName().equals(bucketName) && admission.key().equals(key))
                .toList();
    }

    private static Optional<S3OwnershipAdmissions> inScope() {
        ArcContainer container = Arc.container();
        if (container == null || !container.isRunning() || !container.requestContext().isActive()
                || !container.instance(RequestContext.class).get().isApiRequest()) {
            return Optional.empty();
        }
        return Optional.of(container.instance(S3OwnershipAdmissions.class).get());
    }
}
