package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJsonTimestamp;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.SageMakerService.SortOptions;
import io.floci.core.storage.StorageBackend;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.ToLongFunction;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.putInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.readInAccount;
import static io.floci.aws.services.sagemaker.SageMakerService.validation;

/** Shared status, listing, tagging, restart cleanup and failure-reason helpers for SageMaker jobs. */
final class SageMakerJobSupport {

    private static final Logger LOG = Logger.getLogger(SageMakerJobSupport.class);

    static final String IN_PROGRESS = "InProgress";
    static final String STOPPING = "Stopping";
    static final String STOPPED = "Stopped";
    static final String COMPLETED = "Completed";
    static final String FAILED = "Failed";

    static final String SERVICE = "sagemaker";
    static final String HOST = "algo-1";
    static final int STOP_TIMEOUT_SECONDS = 5;
    static final int MAX_REASON_LENGTH = 1024;
    static final int REASON_LOG_LINES = 20;
    static final Duration REASON_LOG_TIMEOUT = Duration.ofSeconds(2);

    private SageMakerJobSupport() {
    }

    static String key(String region, String name) {
        return region + "::" + name;
    }

    static String logStreamName(String jobName, long creationTime) {
        return jobName + "/" + HOST + "-" + Duration.ofMillis(creationTime).toSeconds();
    }

    static AwsException duplicateJob(String arn) {
        return new AwsException("ResourceInUse", "Job name must be unique within an AWS account and region, and a "
                + "job with this name already exists (" + arn + ")", 400);
    }

    static AwsException jobNotFound(String name) {
        return validation("Could not find requested job with name: " + name);
    }

    static AwsException jobNotFoundForUpdate(String name) {
        return validation("Could not find job to update with name: " + name);
    }

    /** {@code detail} after {@code prefix}, cut at its start where both are too long: a log ends with the error. */
    static String reason(String prefix, String detail) {
        String safeDetail = detail == null ? "" : detail;
        int allowed = Math.max(0, MAX_REASON_LENGTH - prefix.length());
        int start = Math.max(0, safeDetail.length() - allowed);
        if (start > 0 && Character.isLowSurrogate(safeDetail.charAt(start))) {
            start++;
        }
        return prefix + safeDetail.substring(start);
    }

    /** {@code reasons}, cut at its end where it is too long: a list of objects that failed starts with the first. */
    static String startOf(String reasons) {
        int end = Math.min(reasons.length(), MAX_REASON_LENGTH);
        if (end < reasons.length() && Character.isHighSurrogate(reasons.charAt(end - 1))) {
            end--;
        }
        return reasons.substring(0, end);
    }

    /** Refuses a job whose input names no object. Recorded for processing and training jobs. */
    static void requireInputObjects(S3Service s3Service, String location, String region, String roleArn) {
        S3Uri uri = S3Uri.parse(location);
        boolean found;
        try {
            found = !s3Service.listObjects(uri.bucket(), uri.key(), null, 1).isEmpty();
        } catch (AwsException e) {
            LOG.debugv("Could not list S3 input {0}: {1}", location, e.getMessage());
            found = false;
        }
        if (!found) {
            throw validation("No S3 objects found under S3 URL \"" + location + "\" given in input data source. "
                    + "Please ensure that the bucket exists in the selected region (" + region + "), that objects "
                    + "exist under that S3 prefix, and that the role \"" + roleArn
                    + "\" has \"s3:ListBucket\" permissions on bucket \"" + uri.bucket() + "\".");
        }
    }

    static String exitedReason(ContainerLifecycleManager lifecycleManager, String containerId, int exitCode) {
        String log = lifecycleManager.lastLogLines(containerId, REASON_LOG_LINES, REASON_LOG_TIMEOUT);
        return reason("AlgorithmError: Container exited with code " + exitCode
                + (log.isEmpty() ? "" : ": "), log);
    }

    static Instant time(JsonNode request, String member) {
        return AwsJsonTimestamp.epochSeconds(request, member, "SerializationException");
    }

    static boolean within(long millis, Instant after, Instant before) {
        return (after == null || millis >= after.toEpochMilli()) && (before == null || millis < before.toEpochMilli());
    }

    static <T> PaginatedResult<T> listJobs(StorageBackend<String, T> jobs, RegionResolver regionResolver,
                                           JsonNode request, String region, String operation,
                                           String defaultSortOrder, int defaultLimit,
                                           Function<T, String> nameOf, Function<T, String> statusOf,
                                           ToLongFunction<T> creationTimeOf, ToLongFunction<T> lastModifiedTimeOf) {
        SortOptions sort = SageMakerService.sortOptions(request, "CreationTime", defaultSortOrder,
                "Name", "CreationTime", "Status");
        String nameContains = SageMakerService.text(request, "NameContains");
        String status = SageMakerService.text(request, "StatusEquals");
        Instant createdAfter = time(request, "CreationTimeAfter");
        Instant createdBefore = time(request, "CreationTimeBefore");
        Instant modifiedAfter = time(request, "LastModifiedTimeAfter");
        Instant modifiedBefore = time(request, "LastModifiedTimeBefore");

        Function<T, String> cursorOf = cursorOf(sort.sortBy(), nameOf, statusOf, creationTimeOf);
        Comparator<String> order = "Descending".equals(sort.sortOrder())
                ? Comparator.reverseOrder() : Comparator.naturalOrder();
        List<T> matching = jobs.scan(k -> k.startsWith(region + "::")).stream()
                .filter(job -> nameContains == null || nameOf.apply(job).contains(nameContains))
                .filter(job -> status == null || status.equals(statusOf.apply(job)))
                .filter(job -> within(creationTimeOf.applyAsLong(job), createdAfter, createdBefore))
                .filter(job -> within(lastModifiedTimeOf.applyAsLong(job), modifiedAfter, modifiedBefore))
                .sorted(Comparator.comparing(cursorOf, order))
                .toList();
        String filters = Arrays.asList(sort, nameContains, status, createdAfter, createdBefore, modifiedAfter,
                modifiedBefore).toString();
        String namespace = String.join(":", operation, regionResolver.getAccountId(), region,
                Base64Url.encode(filters));
        String token = SageMakerService.text(request, "NextToken");
        return Pagination.paginate(matching, cursorOf,
                JsonNodes.asInt(request.path("MaxResults"), defaultLimit),
                token == null || token.isEmpty() ? null : token, namespace,
                ignored -> validation("Invalid NextToken."), order);
    }

    private static <T> Function<T, String> cursorOf(String sortBy, Function<T, String> nameOf,
                                                    Function<T, String> statusOf, ToLongFunction<T> creationTimeOf) {
        return switch (sortBy) {
            case "Name" -> nameOf;
            case "Status" -> job -> statusOf.apply(job) + ":" + nameOf.apply(job);
            default -> job -> String.format(Locale.ROOT, "%019d:%s",
                    creationTimeOf.applyAsLong(job), nameOf.apply(job));
        };
    }

    static <T> Map<String, String> storedTags(StorageBackend<String, T> jobs, RegionResolver regionResolver,
                                              String arn, Function<T, Map<String, String>> tagsOf) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = regionResolver.getAccountId();
        if (!account.equals(parsed.accountId())) {
            return Map.of();
        }
        return readInAccount(jobs, account, key(parsed.region(), parsed.resourceAfterType()))
                .<Map<String, String>>map(job -> new LinkedHashMap<>(tagsOf.apply(job)))
                .orElse(Map.of());
    }

    static <T> T taggedJob(StorageBackend<String, T> jobs, RegionResolver regionResolver,
                           JsonNode request, String region) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(SageMakerService.required(request, "ResourceArn"));
        String name = arn.resourceAfterType();
        return Optional.of(key(region, name))
                .filter(k -> region.equals(arn.region()) && regionResolver.getAccountId().equals(arn.accountId()))
                .flatMap(jobs::get)
                .orElseThrow(() -> jobNotFound(name));
    }

    static ObjectNode tagsResponse(ObjectMapper mapper, Map<String, String> tags) {
        ObjectNode out = mapper.createObjectNode();
        out.set("Tags", SageMakerService.tagsArray(mapper, tags));
        return out;
    }

    /** Marks interrupted jobs on restart and returns true if any job was interrupted. */
    static <T> boolean finishInterruptedJobs(StorageBackend<String, T> jobs, RegionResolver regionResolver,
                                             Function<T, String> statusOf, BiConsumer<T, Boolean> finishAsStopping,
                                             String kind, Logger log) {
        if (jobs instanceof AccountAwareStorageBackend<T> aware) {
            aware.moveLegacyEntriesToTheDefaultAccount();
        }
        boolean interrupted = false;
        for (AccountEntry<T> entry : AccountAwareStorageBackend.entriesInEveryAccount(
                jobs, regionResolver.getDefaultAccountId(), k -> true)) {
            T job = entry.value();
            String status = statusOf.apply(job);
            switch (status) {
                case STOPPING -> finishAsStopping.accept(job, true);
                case IN_PROGRESS -> finishAsStopping.accept(job, false);
                default -> {
                    continue;
                }
            }
            interrupted = true;
            try {
                putInAccount(jobs, entry.accountId(), entry.key(), job);
            } catch (RuntimeException e) {
                log.errorv(e, "Could not save interrupted {0} job {1} in account {2}",
                        kind, entry.key(), entry.accountId());
            }
        }
        return interrupted;
    }
}
