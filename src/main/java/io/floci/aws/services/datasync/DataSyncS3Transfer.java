package io.floci.aws.services.datasync;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.datasync.model.DataSyncTransferCounters;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/**
 * The work of a task execution between two S3 buckets, a phase at a time: what differs between them, the copy of it,
 * and the check of the result. Each phase lists both buckets when it runs, so it can be repeated.
 */
@ApplicationScoped
public class DataSyncS3Transfer {

    private static final Logger LOG = Logger.getLogger(DataSyncS3Transfer.class);

    static final String ACCESS_ERROR_CODE = "FsS3UnableToConnectToEndpoint";

    /** The smallest object the infrequent access and archive classes bill for; DataSync keeps smaller ones in Standard. */
    private static final long MINIMUM_BILLED_OBJECT_SIZE = 128L * 1024;

    private static final String STANDARD = "STANDARD";

    private final S3Service s3;
    private final DataSyncBucketAccess access;

    @Inject
    public DataSyncS3Transfer(S3Service s3, DataSyncBucketAccess access) {
        this.s3 = s3;
        this.access = access;
    }

    /** One side of a transfer. {@code prefix} is empty or ends with a slash. */
    record Bucket(String arn, String name, String prefix, String roleArn, String storageClass) {

        String key(String relativeKey) {
            return prefix + relativeKey;
        }

        String objectArn(String relativeKey) {
            return arn + "/" + key(relativeKey);
        }
    }

    /** What one task execution transfers, and how. */
    record Job(String taskArn, String accountId, String region, Bucket source, Bucket destination, JsonNode options,
               DataSyncFilter includes, DataSyncFilter excludes, boolean enhanced) {

        boolean has(String option, String value) {
            return value.equals(JsonNodes.asText(options.path(option), ""));
        }

        /** Whether the include filters, which bound what is scanned on both sides, let the key in. */
        boolean scans(String relativeKey) {
            return includes.isEmpty() || includes.matches("/" + relativeKey);
        }

        boolean admits(String relativeKey) {
            return scans(relativeKey) && !excludes.matches("/" + relativeKey);
        }
    }

    /** The counters after a phase, and whether everything it had to do was done. */
    record PhaseOutcome(DataSyncTransferCounters counters, boolean complete) {
    }

    /** A bucket the execution cannot use, which ends it. */
    static final class UnreachableBucketException extends RuntimeException {
        UnreachableBucketException(String message) {
            super(message);
        }
    }

    /** What the two buckets hold and what the job has to do about it. */
    private record Plan(List<S3Object> admitted, Map<String, S3Object> toWrite, Map<String, S3Object> destination,
                        List<String> toDelete) {
    }

    PhaseOutcome prepare(Job job, DataSyncTransferCounters counters) {
        Plan plan = plan(job);
        long bytes = plan.toWrite().values().stream().mapToLong(S3Object::getSize).sum();
        long prepared = job.enhanced() && !job.has("TransferMode", "ALL") ? plan.toWrite().size() : 0;
        return new PhaseOutcome(
                counters.prepared(plan.toWrite().size(), bytes, plan.toDelete().size(), prepared), true);
    }

    /**
     * Copies what differs until {@code cancelled}, and goes on past an object it cannot copy. The keys it copied are
     * added to {@code transferred}.
     */
    PhaseOutcome transfer(Job job, DataSyncTransferCounters counters, BooleanSupplier cancelled,
                          Set<String> transferred) {
        Plan plan = plan(job);
        long files = 0;
        long bytes = 0;
        long deleted = 0;
        boolean complete = true;
        for (Map.Entry<String, S3Object> entry : plan.toWrite().entrySet()) {
            if (cancelled.getAsBoolean()) {
                break;
            }
            String relativeKey = entry.getKey();
            try {
                bytes += copy(job, relativeKey, plan.destination().get(relativeKey));
                files++;
                transferred.add(relativeKey);
            } catch (AwsException e) {
                LOG.infov("DataSync task {0} could not transfer {1}: {2}", job.taskArn(), relativeKey, e.getMessage());
                complete = false;
            }
        }
        for (String relativeKey : plan.toDelete()) {
            if (cancelled.getAsBoolean()) {
                break;
            }
            try {
                require(job, job.destination(), "DeleteObject", relativeKey);
                s3.deleteObject(job.destination().name(), job.destination().key(relativeKey));
                deleted++;
            } catch (AwsException e) {
                LOG.infov("DataSync task {0} could not delete {1}: {2}", job.taskArn(), relativeKey, e.getMessage());
                complete = false;
            }
        }
        long skipped = plan.admitted().size() - plan.toWrite().size();
        return new PhaseOutcome(counters.transferred(files, bytes, skipped, deleted), complete);
    }

    /** Compares the {@code transferred} objects, or every one the filters admit, with what the destination holds now. */
    PhaseOutcome verify(Job job, DataSyncTransferCounters counters, Set<String> transferred) {
        if (job.has("VerifyMode", "NONE")) {
            return new PhaseOutcome(counters, true);
        }
        Map<String, S3Object> source = list(job, job.source());
        Map<String, S3Object> destination = list(job, job.destination());
        Set<String> verified = job.has("VerifyMode", DataSyncService.VERIFY_MODE_ONLY_FILES_TRANSFERRED)
                ? transferred
                : source.keySet().stream().filter(job::admits).collect(Collectors.toSet());
        boolean complete = verified.stream().allMatch(relativeKey -> source.containsKey(relativeKey)
                && destination.containsKey(relativeKey)
                && same(job, source.get(relativeKey), destination.get(relativeKey)));
        return new PhaseOutcome(counters.verified(verified.size()), complete);
    }

    private Plan plan(Job job) {
        Map<String, S3Object> source = list(job, job.source());
        Map<String, S3Object> destination = list(job, job.destination());
        List<S3Object> admitted = new ArrayList<>();
        Map<String, S3Object> toWrite = new TreeMap<>();
        boolean all = job.has("TransferMode", "ALL");
        boolean overwrites = !job.has("OverwriteMode", "NEVER");
        source.forEach((relativeKey, object) -> {
            if (!job.admits(relativeKey)) {
                return;
            }
            admitted.add(object);
            S3Object held = destination.get(relativeKey);
            if (held == null || (overwrites && (all || !same(job, object, held)))) {
                toWrite.put(relativeKey, object);
            }
        });
        List<String> toDelete = job.has("PreserveDeletedFiles", "REMOVE")
                ? destination.keySet().stream()
                        .filter(relativeKey -> job.scans(relativeKey) && !source.containsKey(relativeKey)).toList()
                : List.of();
        return new Plan(admitted, toWrite, destination, toDelete);
    }

    /** The objects under the bucket's prefix by their key relative to it, folder markers aside. */
    private Map<String, S3Object> list(Job job, Bucket bucket) {
        Optional<String> refusal = access.roleRefusal(bucket.roleArn(), job.accountId(), job.taskArn())
                .or(() -> access.refusal(bucket.roleArn(), "ListObjectsV2", bucket.arn(), job.region()));
        if (refusal.isPresent()) {
            throw new UnreachableBucketException(refusal.get());
        }
        Map<String, S3Object> objects = new TreeMap<>();
        try {
            for (S3Object object : s3.listObjects(bucket.name(), bucket.prefix(), null, -1)) {
                String relativeKey = relativeKey(bucket, object);
                if (!relativeKey.isEmpty() && !relativeKey.endsWith("/")) {
                    objects.put(relativeKey, object);
                }
            }
        } catch (AwsException e) {
            throw new UnreachableBucketException("Could not list bucket " + bucket.name() + ": " + e.getMessage());
        }
        return objects;
    }

    private static String relativeKey(Bucket bucket, S3Object object) {
        return object.getKey().substring(bucket.prefix().length());
    }

    /** Copies one object and returns its size. {@code held} is what the destination holds under the key, if anything. */
    private long copy(Job job, String relativeKey, S3Object held) {
        Bucket source = job.source();
        Bucket destination = job.destination();
        require(job, source, "GetObject", relativeKey);
        S3Object object = readable(source, relativeKey);
        PutObjectOptions options = new PutObjectOptions()
                .withContentEncoding(object.getContentEncoding())
                .withContentDisposition(object.getContentDisposition())
                .withStorageClass(storageClass(job, object, held));
        require(job, destination, "PutObject", relativeKey);
        if (copiesTags(job)) {
            require(job, source, "GetObjectTagging", relativeKey);
            Map<String, String> tags = tags(object);
            if (!tags.isEmpty()) {
                require(job, destination, "PutObjectTagging", relativeKey);
                options.withTagging(tags);
            }
        }
        byte[] data = object.getData();
        s3.putObject(destination.name(), destination.key(relativeKey), data, object.getContentType(),
                copiesMetadata(job) ? metadata(object) : Map.of(), options);
        return data.length;
    }

    /** The object with its data, which an archived object and one encrypted with a customer's own key do not give. */
    private S3Object readable(Bucket bucket, String relativeKey) {
        S3Object object = withData(bucket, relativeKey);
        s3.requireArchivedObjectReadable(object);
        return object;
    }

    private S3Object withData(Bucket bucket, String relativeKey) {
        S3Object object = s3.getObject(bucket.name(), bucket.key(relativeKey));
        if (object.getSseCustomerAlgorithm() != null) {
            throw new AwsException("InvalidRequest", "The object is encrypted with a customer-provided key.", 400);
        }
        return object;
    }

    private void require(Job job, Bucket bucket, String operation, String relativeKey) {
        access.refusal(bucket.roleArn(), operation, bucket.objectArn(relativeKey), job.region())
                .ifPresent(refusal -> {
                    throw new AwsException("AccessDenied", refusal, 403);
                });
    }

    /**
     * The class the location asks for. An object already there keeps its own unless the task transfers all data, and
     * one smaller than a class bills for stays in Standard.
     */
    private static String storageClass(Job job, S3Object object, S3Object held) {
        if (held != null && !job.has("TransferMode", "ALL")) {
            return held.getStorageClass();
        }
        String requested = job.destination().storageClass();
        return switch (requested) {
            case "STANDARD_IA", "ONEZONE_IA", "GLACIER", "DEEP_ARCHIVE" -> billedClass(requested, object);
            case "GLACIER_INSTANT_RETRIEVAL" -> billedClass("GLACIER_IR", object);
            default -> requested;
        };
    }

    private static String billedClass(String storageClass, S3Object object) {
        return object.getSize() < MINIMUM_BILLED_OBJECT_SIZE ? STANDARD : storageClass;
    }

    /**
     * Whether the destination's object has the content of the source's, and its user metadata and tags where the job
     * copies them. System metadata does not count: DataSync copies it only along with a change of these.
     */
    private boolean same(Job job, S3Object object, S3Object held) {
        if (object.getSize() != held.getSize()
                || (copiesMetadata(job) && !metadata(object).equals(metadata(held)))
                || (copiesTags(job) && !tags(object).equals(tags(held)))) {
            return false;
        }
        if (Objects.equals(object.getETag(), held.getETag())) {
            return true;
        }
        if (isContentDigest(object) && isContentDigest(held)) {
            return false;
        }
        return sameData(job, object, held);
    }

    /** Whether the ETag is the MD5 of the content: not of a multipart upload, nor under a KMS or customer key. */
    private static boolean isContentDigest(S3Object object) {
        String encryption = object.getServerSideEncryption();
        return object.getETag() != null && !object.getETag().contains("-")
                && (encryption == null || "AES256".equals(encryption))
                && object.getSseCustomerAlgorithm() == null;
    }

    private boolean sameData(Job job, S3Object object, S3Object held) {
        String sourceKey = relativeKey(job.source(), object);
        String destinationKey = relativeKey(job.destination(), held);
        try {
            require(job, job.source(), "GetObject", sourceKey);
            require(job, job.destination(), "GetObject", destinationKey);
            return Arrays.equals(withData(job.source(), sourceKey).getData(),
                    withData(job.destination(), destinationKey).getData());
        } catch (AwsException e) {
            LOG.debugv("DataSync task {0} could not compare {1}: {2}", job.taskArn(), sourceKey, e.getMessage());
            return false;
        }
    }

    private static boolean copiesMetadata(Job job) {
        return !job.has("ObjectMetadata", "NONE");
    }

    private static boolean copiesTags(Job job) {
        return !job.has("ObjectTags", "NONE");
    }

    private static Map<String, String> tags(S3Object object) {
        return object.getTags() != null ? object.getTags() : Map.of();
    }

    private static Map<String, String> metadata(S3Object object) {
        return object.getMetadata() != null ? object.getMetadata() : Map.of();
    }
}
